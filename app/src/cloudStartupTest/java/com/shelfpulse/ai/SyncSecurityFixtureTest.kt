package com.shelfpulse.ai

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.sync.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SyncSecurityFixtureTest {
    @Test fun actualKeystoreMigrationRevocationAndDatabaseUpgrade() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        assertEquals(0, app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertFalse(android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
        val prefs = SyncPreferences(app)
        val legacy = app.getSharedPreferences(SyncPreferences.LEGACY_NAME, Context.MODE_PRIVATE)
        // The isolated emulator contains synthetic data only. Never call HTTP.
        check(prefs.clearSyncCredentials().isSuccess)
        val fakeToken = "fixture-legacy-token-9b4f"
        check(legacy.edit().putString("sync_token", fakeToken).putBoolean("sync_enabled", true).commit())
        val migrated = prefs.readState()
        assertEquals(SyncStorageIssue.REAUTH_REQUIRED, migrated.issue)
        assertFalse(migrated.config.enabled)
        assertFalse(legacy.contains("sync_token"))
        assertNull(migrated.binding())
        val token = "fixture-encrypted-token-c8e3"
        val config = SyncConfig(enabled = true, endpointUrl = "https://example.invalid/first", bearerToken = token, autoSyncOnSave = true)
        assertTrue(prefs.saveSyncConfig(config).isSuccess)
        val first = requireNotNull(prefs.readState().binding())
        assertEquals(first.connectionId, prefs.captureAutoSave().connectionId)
        val rawFile = File(app.applicationInfo.dataDir, "shared_prefs/${SyncPreferences.SECURE_NAME}.xml")
        assertTrue(rawFile.isFile)
        val raw = rawFile.readText()
        assertFalse(raw.contains(token)); assertFalse(raw.contains("sync_token")); assertFalse(raw.contains(config.endpointUrl))
        assertTrue(prefs.saveSyncConfig(config.copy(autoSyncOnSave = false)).isSuccess)
        assertEquals(first.connectionId, prefs.readState().binding()?.connectionId)
        assertTrue(prefs.saveSyncConfig(config.copy(bearerToken = "fixture-replacement-token")).isSuccess)
        val second = requireNotNull(prefs.readState().binding())
        assertNotEquals(first.connectionId, second.connectionId)
        // Simulate a durable denial marker left before credential deletion.
        // The encrypted store still exists, yet a new reader must fail closed.
        val denial = app.getSharedPreferences(SyncPreferences.BLOCK_NAME, Context.MODE_PRIVATE)
        assertTrue(denial.edit().putBoolean(SyncPreferences.KEY_BLOCKED, true).commit())
        assertTrue(rawFile.exists())
        val recreated = SyncPreferences(app)
        assertEquals(SyncStorageIssue.UNAVAILABLE, recreated.readState().issue)
        assertNull(recreated.captureManualBinding())
        assertEquals("HELD", recreated.captureAutoSave().status)
        val unreadableBytes = rawFile.readBytes()
        assertTrue(recreated.saveSyncConfig(SyncConfig()).isFailure)
        assertTrue(recreated.saveSyncConfig(config).isFailure)
        assertTrue(rawFile.exists())
        assertArrayEquals(unreadableBytes, rawFile.readBytes())
        assertTrue(denial.getBoolean(SyncPreferences.KEY_BLOCKED, false))
        // When the temporary read denial clears, the same credential and
        // connection must still be present, not silently reset by Save.
        assertTrue(denial.edit().remove(SyncPreferences.KEY_BLOCKED).commit())
        assertEquals(second.connectionId, recreated.readState().binding()?.connectionId)
        assertEquals("fixture-replacement-token", recreated.readState().config.bearerToken)
        // Explicitly confirmed Disconnect is the sole recovery action while
        // blocked, and a subsequent new connection must rotate the identity.
        assertTrue(denial.edit().putBoolean(SyncPreferences.KEY_BLOCKED, true).commit())
        assertEquals(SyncStorageIssue.UNAVAILABLE, recreated.readState().issue)
        assertTrue(recreated.clearSyncCredentials().isSuccess)
        assertFalse(rawFile.exists())
        assertTrue(recreated.saveSyncConfig(config).isSuccess)
        val recovered = requireNotNull(recreated.readState().binding())
        assertNotEquals(second.connectionId, recovered.connectionId)

        // Two settings sheets capture the same generation. A successful
        // disconnect retires both copies, even if reconnect uses identical values.
        val a = prefs.openSettingsDraft()
        val b = recreated.openSettingsDraft()
        assertEquals(a.generation, b.generation)
        assertTrue(recreated.updateSettingsDraft(b.generation, SyncConfig(), explicitDisconnect = true).isSuccess)
        assertNull(prefs.readState().binding())
        assertTrue(prefs.updateSettingsDraft(a.generation, a.state.config).exceptionOrNull() is SyncSettingsChangedException)
        // The connector's actual I/O preflight must reject before opening the
        // synthetic .invalid URL; no real network request is attempted.
        assertTrue(HttpSyncConnector().testConnection(a.state.config) {
            prefs.admitSettingsTest(a.generation)
        }.exceptionOrNull() is SyncSettingsChangedException)
        val emptyDraft = prefs.openSettingsDraft()
        assertTrue(prefs.updateSettingsDraft(emptyDraft.generation, config).isSuccess)
        val newBinding = requireNotNull(prefs.readState().binding())
        assertNotEquals(recovered.connectionId, newBinding.connectionId)
        assertTrue(prefs.updateSettingsDraft(a.generation, SyncConfig(), explicitDisconnect = true)
            .exceptionOrNull() is SyncSettingsChangedException)
        assertTrue(prefs.updateSettingsDraft(emptyDraft.generation, config).exceptionOrNull() is SyncSettingsChangedException)
        assertEquals(newBinding.connectionId, prefs.readState().binding()?.connectionId)
        assertEquals(token, prefs.readState().config.bearerToken)

        val beforeRotation = prefs.openSettingsDraft()
        val newToken = config.copy(bearerToken = "fixture-rotated-after-open")
        assertTrue(recreated.updateSettingsDraft(beforeRotation.generation, newToken).isSuccess)
        val rotated = requireNotNull(prefs.readState().binding())
        assertNotEquals(newBinding.connectionId, rotated.connectionId)
        assertTrue(prefs.updateSettingsDraft(beforeRotation.generation, beforeRotation.state.config)
            .exceptionOrNull() is SyncSettingsChangedException)
        val current = prefs.openSettingsDraft()
        assertTrue(prefs.admitSettingsTest(current.generation).isSuccess)
        assertTrue(prefs.updateSettingsDraft(current.generation, newToken.copy(autoSyncOnSave = false)).isSuccess)
        assertEquals(rotated.connectionId, prefs.readState().binding()?.connectionId)
        assertTrue(prefs.admitSettingsTest(current.generation).exceptionOrNull() is SyncSettingsChangedException)

        // Inject failure only at marker cleanup, after actual encrypted store
        // deletion. Credential removal is still successful but reconnect is blocked.
        val beforeFailedCleanup = prefs.openSettingsDraft()
        assertTrue(prefs.clearSyncCredentialsWithMarkerCleanup { false }.isSuccess)
        assertFalse(rawFile.exists())
        assertTrue(denial.getBoolean(SyncPreferences.KEY_BLOCKED, false))
        assertEquals(SyncStorageIssue.UNAVAILABLE, prefs.readState().issue)
        assertTrue(prefs.updateSettingsDraft(beforeFailedCleanup.generation, config)
            .exceptionOrNull() is SyncSettingsChangedException)
        val blockedDraft = prefs.openSettingsDraft()
        assertTrue(prefs.updateSettingsDraft(blockedDraft.generation, config)
            .exceptionOrNull() is SyncStorageUnavailableException)
        assertTrue(prefs.admitSettingsTest(blockedDraft.generation)
            .exceptionOrNull() is SyncStorageUnavailableException)
        assertTrue(prefs.updateSettingsDraft(blockedDraft.generation, SyncConfig(), explicitDisconnect = true).isSuccess)
        assertFalse(denial.getBoolean(SyncPreferences.KEY_BLOCKED, false))
        assertNull(prefs.readState().issue)
        assertTrue(prefs.clearSyncCredentials().isSuccess)
        assertNull(prefs.readState().binding()); assertTrue(prefs.readState().config.bearerToken.isEmpty())
        assertFalse(legacy.contains("sync_token"))
        verifyLocalDisconnectRetirement(app, prefs, config)
        // A third party could never receive an old row because no old queue has a matching ID.
        val name = "sync-migration-fixture.db"
        check(app.deleteDatabase(name) || !app.getDatabasePath(name).exists())
        fun open() = Room.databaseBuilder(app, ShelfPulseDatabase::class.java, name)
            .addMigrations(ShelfPulseDatabase.MIGRATION_6_7, ShelfPulseDatabase.MIGRATION_7_8).build()
        try {
            val before = open()
            try {
                val db = before
                val saved = db.inventoryDao().insertSession(InventorySessionEntity(timestamp = 10, shelfLocation = "Synthetic old", totalCount = 2, operatorNotes = "fixture", mode = "LIVE_SCAN", syncStatus = "QUEUED"))
                db.inventoryDao().insertScanRecords(listOf(ShelfScanRecordEntity(sessionId = saved, x1 = 1f, y1 = 2f, x2 = 3f, y2 = 4f, confidence = .9f, classId = 0)))
                db.inventoryDao().insertSession(InventorySessionEntity(timestamp = 11, shelfLocation = "Synthetic failed", totalCount = 3, operatorNotes = "", mode = "VIDEO_AUDIT", syncStatus = "FAILED"))
                db.inventoryDao().insertSession(InventorySessionEntity(timestamp = 12, shelfLocation = "Synthetic synced", totalCount = 1, operatorNotes = "", mode = "SNAP_AND_VERIFY", syncStatus = "SYNCED", lastSyncedAt = 15))
                db.productCatalogDao().upsertProduct(ProductCatalogEntity("fixture", "Example"))
            } finally { before.close() }
            // Construct the exact pre-migration table shape (v6 = same schema minus new binding, revision and recipient fields).
            SQLiteDatabase.openDatabase(app.getDatabasePath(name).absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
                old.execSQL("DROP TABLE sync_recipient_settlements")
                old.execSQL("DROP TABLE sync_uncertain_recipients")
                old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncConnectionId")
                old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncRevision")
                old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncRecipientLabel")
                old.version = 6
            }
            val after = open()
            try {
                val db = after
                val repo = InventoryRepository(db.inventoryDao(), db.productCatalogDao())
                val rows = repo.allSessions.first()
                assertEquals(3, rows.size)
                val old = rows.single { it.shelfLocation == "Synthetic old" }
                assertEquals("UNCERTAIN", old.syncStatus); assertNull(old.syncRecipientLabel); assertNull(old.syncConnectionId)
                assertEquals(listOf(null), old.unresolvedSyncRecipients.map { it.connectionId })
                assertEquals(listOf(null), old.unresolvedSyncRecipients.map { it.recipientLabel })
                assertEquals(1, repo.getRecordsForSession(old.id).size)
                val legacyFailed = rows.single { it.shelfLocation == "Synthetic failed" }
                val legacySynced = rows.single { it.shelfLocation == "Synthetic synced" }
                assertEquals("UNCERTAIN", legacyFailed.syncStatus)
                assertEquals(listOf(null), legacyFailed.unresolvedSyncRecipients.map { it.connectionId })
                assertEquals("SYNCED", legacySynced.syncStatus)
                assertTrue(legacySynced.unresolvedSyncRecipients.isEmpty())
                assertEquals("Example", db.productCatalogDao().getByBarcode("fixture")?.name)
                assertTrue(repo.getPendingSyncSessions().isEmpty())
                assertTrue(repo.queueForSync(old, second))
                val queued = requireNotNull(repo.getSessionById(old.id))
                assertEquals(1L, queued.syncRevision)
                assertEquals(listOf(null), queued.unresolvedSyncRecipients.map { it.connectionId })
                assertTrue(repo.claimQueuedSync(old.id, second, queued.syncRevision))
                assertFalse(repo.finishBoundSync(old.id, first.connectionId, queued.syncRevision + 1, "SYNCED", 100))
                repo.holdInterruptedSends()
                val uncertain = requireNotNull(repo.getSessionById(old.id))
                assertEquals("UNCERTAIN", uncertain.syncStatus)
                assertEquals(second.recipientLabel, uncertain.syncRecipientLabel)
                assertEquals(setOf(null, second.connectionId), uncertain.unresolvedSyncRecipients.map { it.connectionId }.toSet())
                assertEquals(second.recipientLabel, uncertain.unresolvedSyncRecipients.single { it.connectionId == second.connectionId }.recipientLabel)
                assertFalse(repo.queueForSync(old, recovered))
                assertTrue(repo.queueForSync(uncertain, recovered))
                repo.holdRetiredConnectionRows(second.connectionId)
                val newQueued = requireNotNull(repo.getSessionById(old.id))
                assertEquals("QUEUED", newQueued.syncStatus)
                assertEquals(recovered.connectionId, newQueued.syncConnectionId)
                assertFalse(repo.claimQueuedSync(old.id, second, queued.syncRevision))
                // A manual retry authorized for a new receiver is held before
                // transmission. Old uncertainty and recipients survive both
                // the new QUEUED state and HELD, and stale confirmations fail.
                assertEquals(uncertain.unresolvedSyncRecipients, newQueued.unresolvedSyncRecipients)
                assertTrue(repo.finishBoundSync(old.id, recovered.connectionId, newQueued.syncRevision, "HELD"))
                val held = requireNotNull(repo.getSessionById(old.id))
                assertEquals("HELD", held.syncStatus)
                assertEquals(uncertain.unresolvedSyncRecipients, held.unresolvedSyncRecipients)
                assertFalse(repo.queueForSync(uncertain, recovered))
                assertTrue(repo.queueForSync(held, recovered))

                // Secure read becomes unavailable after claiming, before send.
                // Use fake transport; the exact existing authorization returns
                // to QUEUED and all historical recipients remain.
                val valid = SyncPreferenceState(config, recovered.connectionId)
                var state = valid
                assertTrue(processBoundSync({ state }, repo::getPendingSyncSessions, { row, binding ->
                    val claimed = repo.claimQueuedSync(row.id, binding, row.syncRevision)
                    if (claimed) state = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
                    claimed
                }, { row, status, time -> repo.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time) }) { _, _ ->
                    error("A blocked read must not reach transport")
                })
                val deferred = requireNotNull(repo.getSessionById(old.id))
                assertEquals("QUEUED", deferred.syncStatus)
                assertEquals(held.unresolvedSyncRecipients, deferred.unresolvedSyncRecipients)
                state = valid
                var sends = 0
                assertFalse(processBoundSync({ state }, repo::getPendingSyncSessions,
                    { row, binding -> repo.claimQueuedSync(row.id, binding, row.syncRevision) },
                    { row, status, time -> repo.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time) }) { row, _ ->
                    assertEquals(old.id, row.id); sends++
                    Result.failure(IllegalStateException("Synthetic uncertain result"))
                })
                assertEquals(1, sends)
                val twice = requireNotNull(repo.getSessionById(old.id))
                assertEquals("UNCERTAIN", twice.syncStatus)
                assertEquals(setOf(null, second.connectionId, recovered.connectionId), twice.unresolvedSyncRecipients.map { it.connectionId }.toSet())
                // Same receiver uncertainty is deduplicated across repeated attempts.
                assertTrue(repo.queueForSync(twice, recovered))
                val repeat = requireNotNull(repo.getSessionById(old.id))
                assertTrue(repo.claimQueuedSync(old.id, recovered, repeat.syncRevision))
                repo.holdInterruptedSends()
                val deduped = requireNotNull(repo.getSessionById(old.id))
                assertEquals(3, deduped.unresolvedSyncRecipients.size)
                assertEquals(twice.unresolvedSyncRecipients, deduped.unresolvedSyncRecipients)
                // Even a later successful delivery does not resolve earlier writes.
                assertTrue(repo.queueForSync(deduped, recovered))
                val final = requireNotNull(repo.getSessionById(old.id))
                assertTrue(repo.claimQueuedSync(old.id, recovered, final.syncRevision))
                assertTrue(repo.finishBoundSync(old.id, recovered.connectionId, final.syncRevision + 1, "SYNCED", 101))
                val synced = requireNotNull(repo.getSessionById(old.id))
                assertEquals("SYNCED", synced.syncStatus)
                assertEquals(deduped.unresolvedSyncRecipients, synced.unresolvedSyncRecipients)
                // A mistaken explicit-ID insertion must fail, not replace the
                // session and cascade-delete its scans or delivery history.
                val original = requireNotNull(db.inventoryDao().getSessionById(old.id))
                val duplicate = runCatching {
                    db.inventoryDao().saveFullSession(original.copy(totalCount = 999), emptyList())
                }
                assertTrue(duplicate.exceptionOrNull() is android.database.sqlite.SQLiteConstraintException)
                assertEquals(synced, requireNotNull(repo.getSessionById(old.id)))
                assertEquals(1, repo.getRecordsForSession(old.id).size)
                assertTrue(repo.getPendingSyncSessions().isEmpty())
                db.inventoryDao().insertSession(InventorySessionEntity(timestamp = 20, shelfLocation = "Synthetic post upgrade", totalCount = 9, operatorNotes = "", mode = "SNAP_AND_VERIFY"))
            } finally { after.close() }
            // Same-schema forward-compatible reopen must preserve both old
            // and post-upgrade local records without destructive migration.
            val reopened = open()
            try {
                val repo = InventoryRepository(reopened.inventoryDao(), reopened.productCatalogDao())
                val rows = repo.allSessions.first()
                assertEquals(4, rows.size)
                val old = rows.single { it.shelfLocation == "Synthetic old" }
                assertEquals(2, old.totalCount)
                assertEquals("SYNCED", old.syncStatus)
                assertEquals(recovered.recipientLabel, old.syncRecipientLabel)
                assertEquals(setOf(null, second.connectionId, recovered.connectionId), old.unresolvedSyncRecipients.map { it.connectionId }.toSet())
                assertEquals(3, old.unresolvedSyncRecipients.size)
                assertEquals(101L, old.lastSyncedAt)
                assertEquals(1, repo.getRecordsForSession(old.id).size)
                assertEquals(9, rows.single { it.shelfLocation == "Synthetic post upgrade" }.totalCount)
                assertEquals("Example", reopened.productCatalogDao().getByBarcode("fixture")?.name)
            } finally { reopened.close() }
            // Construct exact v7 (no settlement table) and verify the additive
            // migration preserves the prior delivery ledger and scans.
            SQLiteDatabase.openDatabase(app.getDatabasePath(name).absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
                old.execSQL("DROP TABLE sync_recipient_settlements")
                old.version = 7
            }
            val migrated7 = open()
            try {
                val repo = InventoryRepository(migrated7.inventoryDao(), migrated7.productCatalogDao())
                val row = repo.allSessions.first().single { it.shelfLocation == "Synthetic old" }
                assertEquals(3, row.syncUncertainRecipients.size)
                assertEquals(0L, row.syncSettlementCount)
                assertEquals(1, repo.getRecordsForSession(row.id).size)
                assertTrue(repo.settleRecipient(row, row.syncUncertainRecipients.first { it.connectionId != null }, true, false))
                assertEquals(1L, repo.getSessionById(row.id)?.syncSettlementCount)
                assertEquals(2, repo.getSessionById(row.id)?.syncUncertainRecipients?.size)
                android.util.Log.i("ShelfPulseSyncQA", "recipient_settlement_migration_7_8_verified")
            } finally { migrated7.close() }
        } finally { app.deleteDatabase(name) }
        // Real Room + Android crypto/provider round-trip, still only synthetic data.
        PortableInventoryAndroidFixture.verify(app)
        PortableBackupUiFixture.verify(app.applicationContext as ShelfPulseApplication)
        android.util.Log.i("ShelfPulseSyncQA", "secure_sync_fixture_passed")
        Unit
    }

    private suspend fun verifyLocalDisconnectRetirement(app: Context, prefs: SyncPreferences, config: SyncConfig) {
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val dao = db.inventoryDao()
        val repo = InventoryRepository(dao, db.productCatalogDao())
        val denial = app.getSharedPreferences(SyncPreferences.BLOCK_NAME, Context.MODE_PRIVATE)
        try {
            assertTrue(prefs.saveSyncConfig(config).isSuccess)
            val old = requireNotNull(prefs.readState().binding())
            fun session(status: String, id: String?, revision: Long) = InventorySessionEntity(
                timestamp = 42L, shelfLocation = "Synthetic local retirement", totalCount = 2,
                operatorNotes = "", mode = "STILL", syncStatus = status,
                syncConnectionId = id, syncRevision = revision, syncRecipientLabel = old.recipientLabel
            )
            val queued = dao.insertSession(session("QUEUED", old.connectionId, 7))
            val prior = com.shelfpulse.ai.data.db.SyncUncertainRecipientEntity(queued, "fixture-prior", "Previous synthetic recipient")
            dao.insertUncertainRecipient(prior)
            val inFlight = dao.insertSession(session("SENDING", old.connectionId, 8))
            val uncertain = dao.insertSession(session("UNCERTAIN", old.connectionId, 9))
            val failed = dao.insertSession(session("FAILED", old.connectionId, 10))

            // A transient denial alone must not change the queue, including a
            // previous-recipient ledger on a newly queued request.
            assertFalse(denial.getBoolean(SyncPreferences.KEY_DISCONNECT_CONFIRMED, false))
            assertTrue(denial.edit().putBoolean(SyncPreferences.KEY_BLOCKED, true).commit())
            assertEquals(SyncStorageIssue.UNAVAILABLE, prefs.readState().issue)
            assertFalse(repo.reconcileRetiredQueuedRows(prefs))
            assertEquals("QUEUED", dao.getSessionById(queued)?.syncStatus)
            assertEquals(7L, dao.getSessionById(queued)?.syncRevision)
            assertEquals(listOf(prior), dao.getSessionWithUncertainty(queued)?.uncertainRecipients)

            // The old binding is unreadable, but physically deleting both
            // credential stores authorizes offline retirement, not delivery.
            val draft = prefs.openSettingsDraft()
            val mutation = prefs.updateSettingsDraft(draft.generation, SyncConfig(), explicitDisconnect = true).getOrThrow()
            assertNull(mutation.previousConnection)
            assertNull(mutation.binding)
            assertTrue(denial.getBoolean(SyncPreferences.KEY_DISCONNECT_CONFIRMED, false))
            assertTrue(repo.reconcileRetiredQueuedRows(SyncPreferences(app)))
            val held = requireNotNull(dao.getSessionWithUncertainty(queued))
            assertEquals("HELD", held.session.syncStatus)
            assertEquals(8L, held.session.syncRevision)
            assertEquals(listOf(prior), held.uncertainRecipients)
            assertEquals("SENDING", dao.getSessionById(inFlight)?.syncStatus)
            assertEquals("UNCERTAIN", dao.getSessionById(uncertain)?.syncStatus)
            assertEquals("FAILED", dao.getSessionById(failed)?.syncStatus)

            // Reconnect clears the proof and creates a new binding. A delayed
            // insertion for the retired receiver is held; the new one remains queued.
            assertTrue(prefs.saveSyncConfig(config).isSuccess)
            val replacement = requireNotNull(prefs.readState().binding())
            assertNotEquals(old.connectionId, replacement.connectionId)
            assertFalse(denial.getBoolean(SyncPreferences.KEY_DISCONNECT_CONFIRMED, false))
            val delayed = dao.insertSession(session("QUEUED", old.connectionId, 0))
            val fresh = dao.insertSession(session("QUEUED", replacement.connectionId, 0))
            assertTrue(repo.reconcileRetiredQueuedRows(prefs))
            assertEquals("HELD", dao.getSessionById(delayed)?.syncStatus)
            assertEquals("QUEUED", dao.getSessionById(fresh)?.syncStatus)
            assertTrue(denial.edit().putBoolean(SyncPreferences.KEY_BLOCKED, true).commit())
            assertFalse(repo.reconcileRetiredQueuedRows(prefs))
            assertEquals("QUEUED", dao.getSessionById(fresh)?.syncStatus)

            // Real credential deletion succeeds even if safety marker cleanup
            // fails. The separate durable revocation proof permits the local
            // correction while secure reads and reconnect remain blocked.
            assertTrue(prefs.clearSyncCredentialsWithMarkerCleanup { false }.isSuccess)
            assertEquals(SyncStorageIssue.UNAVAILABLE, prefs.readState().issue)
            assertTrue(denial.getBoolean(SyncPreferences.KEY_BLOCKED, false))
            assertTrue(denial.getBoolean(SyncPreferences.KEY_DISCONNECT_CONFIRMED, false))
            assertTrue(repo.reconcileRetiredQueuedRows(SyncPreferences(app)))
            assertEquals("HELD", dao.getSessionById(fresh)?.syncStatus)
            assertEquals(1L, dao.getSessionById(fresh)?.syncRevision)
            assertEquals(listOf(prior), dao.getSessionWithUncertainty(queued)?.uncertainRecipients)
            assertEquals("SENDING", dao.getSessionById(inFlight)?.syncStatus)
            assertEquals("UNCERTAIN", dao.getSessionById(uncertain)?.syncStatus)
            assertEquals("FAILED", dao.getSessionById(failed)?.syncStatus)
            assertTrue(prefs.clearSyncCredentials().isSuccess)
            assertNull(prefs.readState().binding())
            android.util.Log.i("ShelfPulseSyncQA", "offline_confirmed_disconnect_queue_retirement_verified")
        } finally {
            prefs.clearSyncCredentials()
            db.close()
        }
    }
}
