package com.shelfpulse.ai

import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.sync.HttpSyncConnector
import com.shelfpulse.ai.data.sync.SyncConfig
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.data.sync.processPreparedBoundSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Actual encrypted preferences, payload formatter, Room revision CAS and
 * uncertainty ledger. The transport is deliberately synthetic: no endpoint
 * is contacted and no installed user's inventory DB is opened by this fixture.
 */
@RunWith(AndroidJUnit4::class)
class SyncPreparedRoomFixtureTest {
    @Test fun localPreparationAndExactAdmissionMaintainRecipientLedger(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.shelfpulse.ai.emulator")
        val db = Room.inMemoryDatabaseBuilder(context, ShelfPulseDatabase::class.java).build()
        val repo = InventoryRepository(db.inventoryDao(), db.productCatalogDao())
        val dao = db.inventoryDao()
        val prefs = SyncPreferences(context)
        val connector = HttpSyncConnector()
        val original = SyncConfig(enabled = true,
            endpointUrl = "https://prepared.example.invalid/private-route-fixture-82caf",
            bearerToken = "prepared-secret-fixture-82caf", autoSyncOnSave = false)
        val replacement = original.copy(endpointUrl = "https://replacement.example.invalid/private-route-fixture-82caf",
            bearerToken = "replacement-secret-fixture-82caf")
        try {
            check(prefs.clearSyncCredentials().isSuccess)
            check(prefs.saveSyncConfig(original).isSuccess)
            val binding = requireNotNull(prefs.readState().binding())
            suspend fun seed(timestamp: Long, revision: Long, price: Double?) =
                dao.insertSession(InventorySessionEntity(timestamp = timestamp,
                    shelfLocation = "Synthetic preparation fixture", totalCount = 2, operatorNotes = "synthetic",
                    mode = "SNAP_AND_VERIFY", unitPrice = price, syncStatus = "QUEUED",
                    syncConnectionId = binding.connectionId, syncRecipientLabel = binding.recipientLabel,
                    syncRevision = revision))
            // SQLite retains this finite price; multiplying by the count
            // overflows to Infinity and JSON rejects it before any claim.
            val malformed = seed(1, 10, Double.MAX_VALUE)
            val stale = seed(2, 20, 1.0)
            val admitted = seed(3, 30, 1.0)
            check(dao.getSessionById(malformed)?.unitPrice == Double.MAX_VALUE)
            val preparedRows = mutableListOf<Long>()
            val claimedRows = mutableListOf<Long>()
            var sends = 0
            val result = processPreparedBoundSync(
                loadState = prefs::readState,
                loadRows = repo::getPendingSyncSessions,
                prepare = { row, config ->
                    preparedRows += row.id
                    val prepared = connector.prepareSession(row, config)
                    if (row.id == malformed) {
                        check(prepared.isFailure)
                        assertEquals("Unable to prepare the sync payload", prepared.exceptionOrNull()?.message)
                    } else {
                        val ready = prepared.getOrThrow()
                        check(!ready.toString().contains("fixture-82caf"))
                        check(!ready.toString().contains("private-route"))
                    }
                    prepared
                },
                claim = { row, expected ->
                    claimedRows += row.id
                    check(row.id != malformed)
                    check(preparedRows.contains(row.id))
                    val before = requireNotNull(repo.getSessionById(row.id))
                    assertEquals("QUEUED", before.syncStatus)
                    assertEquals(row.syncRevision, before.syncRevision)
                    assertEquals(binding.connectionId, expected.connectionId)
                    if (row.id == stale) {
                        // Actual competing CAS changes the revision before
                        // this stale worker claim can execute. No duplicate
                        // claim or transport may follow.
                        assertTrue(repo.finishBoundSync(row.id, expected.connectionId, row.syncRevision, "HELD"))
                        val held = requireNotNull(repo.getSessionById(row.id))
                        assertTrue(repo.queueForSync(held, expected))
                    }
                    repo.claimQueuedSync(row.id, expected, row.syncRevision).also { won ->
                        assertEquals(row.id == admitted, won)
                    }
                },
                finish = { row, status, time ->
                    if (row.id == malformed) {
                        assertEquals(10L, row.syncRevision)
                        assertEquals("HELD", status)
                    } else {
                        assertEquals(admitted, row.id)
                        assertEquals(31L, row.syncRevision)
                        assertEquals("UNCERTAIN", status)
                    }
                    repo.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time)
                },
                send = { prepared, config ->
                    sends++
                    val payload = JSONObject(String(prepared.bytes, Charsets.UTF_8))
                    assertEquals(admitted, payload.getJSONObject("session").getLong("id"))
                    // Avoid assertEquals on credentials: errors must not echo tokens.
                    check(config.bearerToken == original.bearerToken)
                    val sending = requireNotNull(repo.getSessionById(admitted))
                    assertEquals("SENDING", sending.syncStatus)
                    assertEquals(31L, sending.syncRevision)
                    assertEquals(binding.connectionId, sending.syncConnectionId)
                    assertTrue(sending.unresolvedSyncRecipients.isEmpty())
                    assertFalse(repo.finishBoundSync(admitted, binding.connectionId, 30L, "SYNCED"))
                    // A receiver change after actual durable admission cannot
                    // reassign the possible delivery to the replacement.
                    check(prefs.saveSyncConfig(replacement).isSuccess)
                    check(prefs.readState().binding()?.connectionId != binding.connectionId)
                    Result.failure(IllegalStateException("Synthetic possible delivery"))
                }
            )
            assertFalse(result)
            assertEquals(listOf(malformed, stale, admitted), preparedRows)
            assertEquals(listOf(stale, admitted), claimedRows)
            assertEquals(1, sends)
            val held = requireNotNull(repo.getSessionById(malformed))
            assertEquals("HELD", held.syncStatus); assertEquals(11L, held.syncRevision)
            assertTrue(held.unresolvedSyncRecipients.isEmpty())
            val queued = requireNotNull(repo.getSessionById(stale))
            assertEquals("QUEUED", queued.syncStatus); assertEquals(22L, queued.syncRevision)
            assertTrue(queued.unresolvedSyncRecipients.isEmpty())
            val uncertain = requireNotNull(repo.getSessionById(admitted))
            assertEquals("UNCERTAIN", uncertain.syncStatus); assertEquals(32L, uncertain.syncRevision)
            assertEquals(binding.connectionId, uncertain.syncConnectionId)
            val receiver = uncertain.unresolvedSyncRecipients.single()
            assertEquals(binding.connectionId, receiver.connectionId)
            assertEquals(binding.recipientLabel, receiver.recipientLabel)
            check(receiver.recipientLabel?.contains("private-route") == false)
            check(receiver.recipientLabel?.contains("secret") == false)
            assertFalse(repo.finishBoundSync(admitted, binding.connectionId, 31L, "SYNCED"))
            assertEquals(0, repo.holdInterruptedSends())
            // Next worker invocation cannot replay the uncertain row or send
            // the stale old connection via the replacement.
            assertFalse(processPreparedBoundSync(
                loadState = prefs::readState, loadRows = repo::getPendingSyncSessions,
                prepare = { _, _ -> error("Retired row reached preparation") },
                claim = { _, _ -> error("Retired row reached claim") },
                finish = { row, status, time ->
                    assertEquals(stale, row.id); assertEquals("HELD", status)
                    repo.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time)
                },
                send = { _: String, _ -> error("Retired or uncertain row was sent") }
            ))
            assertEquals("HELD", repo.getSessionById(stale)?.syncStatus)
            assertEquals(uncertain, repo.getSessionById(admitted))
            assertTrue(repo.getPendingSyncSessions().isEmpty())
            Log.i("ShelfPulsePreparedQA", "actual_room_preflight_claim_recipient_uncertainty_verified")
        } finally {
            prefs.clearSyncCredentials()
            db.close()
        }
        Unit
    }
}
