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
        assertTrue(recreated.saveSyncConfig(config).isSuccess)
        val recovered = requireNotNull(recreated.readState().binding())
        assertNotEquals(second.connectionId, recovered.connectionId)
        assertTrue(prefs.clearSyncCredentials().isSuccess)
        assertNull(prefs.readState().binding()); assertTrue(prefs.readState().config.bearerToken.isEmpty())
        assertFalse(legacy.contains("sync_token"))
        // A third party could never receive an old row because no old queue has a matching ID.
        val name = "sync-migration-fixture.db"
        check(app.deleteDatabase(name) || !app.getDatabasePath(name).exists())
        fun open() = Room.databaseBuilder(app, ShelfPulseDatabase::class.java, name)
            .addMigrations(ShelfPulseDatabase.MIGRATION_6_7).build()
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
                assertEquals(1, repo.getRecordsForSession(old.id).size)
                assertEquals("UNCERTAIN", rows.single { it.shelfLocation == "Synthetic failed" }.syncStatus)
                assertEquals("SYNCED", rows.single { it.shelfLocation == "Synthetic synced" }.syncStatus)
                assertEquals("Example", db.productCatalogDao().getByBarcode("fixture")?.name)
                assertTrue(repo.getPendingSyncSessions().isEmpty())
                assertTrue(repo.queueForSync(old, second))
                val queued = requireNotNull(repo.getSessionById(old.id))
                assertEquals(1L, queued.syncRevision)
                assertTrue(repo.claimQueuedSync(old.id, second, queued.syncRevision))
                assertFalse(repo.finishBoundSync(old.id, first.connectionId, queued.syncRevision + 1, "SYNCED", 100))
                repo.holdInterruptedSends()
                val uncertain = requireNotNull(repo.getSessionById(old.id))
                assertEquals("UNCERTAIN", uncertain.syncStatus)
                assertEquals(second.recipientLabel, uncertain.syncRecipientLabel)
                assertFalse(repo.queueForSync(old, recovered))
                assertTrue(repo.queueForSync(uncertain, recovered))
                repo.holdRetiredConnectionRows(second.connectionId)
                val newQueued = requireNotNull(repo.getSessionById(old.id))
                assertEquals("QUEUED", newQueued.syncStatus)
                assertEquals(recovered.connectionId, newQueued.syncConnectionId)
                assertFalse(repo.claimQueuedSync(old.id, second, queued.syncRevision))
                assertTrue(repo.claimQueuedSync(old.id, recovered, newQueued.syncRevision))
                repo.holdInterruptedSends()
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
                assertEquals("UNCERTAIN", old.syncStatus)
                assertEquals(recovered.recipientLabel, old.syncRecipientLabel)
                assertEquals(1, repo.getRecordsForSession(old.id).size)
                assertEquals(9, rows.single { it.shelfLocation == "Synthetic post upgrade" }.totalCount)
                assertEquals("Example", reopened.productCatalogDao().getByBarcode("fixture")?.name)
            } finally { reopened.close() }
        } finally { app.deleteDatabase(name) }
        android.util.Log.i("ShelfPulseSyncQA", "secure_sync_fixture_passed")
        Unit
    }
}
