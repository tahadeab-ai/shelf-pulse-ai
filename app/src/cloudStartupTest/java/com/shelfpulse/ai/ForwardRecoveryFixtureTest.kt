package com.shelfpulse.ai

import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Isolated installed-APK test only. The first app build seeds the exact schema-6
 * table shape with app-owned synthetic inventory; the next process migrates it.
 * A higher-code APK with the same package and debug certificate then reopens the
 * actual application database without uninstall, clear-data or destructive fallback.
 * This is not a test of the historical release binary or of a production signer.
 */
@RunWith(AndroidJUnit4::class)
class ForwardRecoveryFixtureTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ShelfPulseApplication
    private val db get() = app.database
    private val photo get() = File(app.filesDir, "recovery-fixture-photo.png")
    // Valid fixed 1x1 PNG; compare bytes, not just whether a file exists.
    private val photoBytes get() = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNoaGgAAAMEAYFL09IQAAAAAElFTkSuQmCC",
        Base64.DEFAULT
    )

    @Suppress("DEPRECATION")
    private fun requireVersion(expected: Int) {
        check(app.packageName == "com.shelfpulse.ai.emulator")
        assertEquals(expected, app.packageManager.getPackageInfo(app.packageName, 0).versionCode)
    }

    private val product get() = ProductCatalogEntity(
        barcode = "RECOVERY-QA", name = "Synthetic catalog", brand = "Example",
        expectedStock = 15, unitPrice = 1.25, updatedAt = 123L
    )

    @Test fun seedSchema6TableShape() = runBlocking {
        requireVersion(13)
        assertTrue("Fixture expects a fresh emulator install", db.inventoryDao().getAllSessions().first().isEmpty())
        check(!photo.exists())
        photo.writeBytes(photoBytes)
        val dao = db.inventoryDao()
        dao.insertSession(InventorySessionEntity(
            id = 1001L, timestamp = 10L, shelfLocation = "Recovery old queued", totalCount = 2,
            operatorNotes = "legacy note", mode = "LIVE_SCAN", syncStatus = "QUEUED",
            photoPath = photo.absolutePath, barcode = product.barcode, productName = product.name
        ))
        dao.insertSession(InventorySessionEntity(
            id = 1002L, timestamp = 11L, shelfLocation = "Recovery old failed", totalCount = 3,
            operatorNotes = "", mode = "VIDEO_AUDIT", syncStatus = "FAILED"
        ))
        dao.insertSession(InventorySessionEntity(
            id = 1003L, timestamp = 12L, shelfLocation = "Recovery old synced", totalCount = 1,
            operatorNotes = "", mode = "SNAP_AND_VERIFY", syncStatus = "SYNCED", lastSyncedAt = 15L
        ))
        dao.insertScanRecords(listOf(ShelfScanRecordEntity(
            id = 2001L, sessionId = 1001L, x1 = 1f, y1 = 2f, x2 = 3f, y2 = 4f,
            confidence = .9f, classId = 0, skuId = product.barcode, embeddingBlob = byteArrayOf(1, 2, 3)
        )))
        db.productCatalogDao().upsertProduct(product)
        // The next instrumentation invocation starts a fresh app process and Room
        // singleton. No production data, no historical APK and no migration bypass.
        db.close()
        SQLiteDatabase.openDatabase(app.getDatabasePath("shelfpulse_inventory.db").absolutePath, null,
            SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.execSQL("DROP TABLE sync_uncertain_recipients")
            old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncConnectionId")
            old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncRevision")
            old.execSQL("ALTER TABLE inventory_sessions DROP COLUMN syncRecipientLabel")
            old.version = 6
            assertEquals(6, old.version)
        }
        Log.i("ShelfPulseRecoveryQA", "recovery_schema6_seeded")
        Unit
    }

    private suspend fun verifyMigratedRows(postUpgrade: Boolean) {
        val dao = db.inventoryDao()
        // First access uses the production Room singleton and its real migrations.
        val rows = dao.getAllSessions().first()
        assertEquals(if (postUpgrade) 4 else 3, rows.size)
        assertEquals(7, db.openHelper.readableDatabase.version)
        val queued = rows.single { it.id == 1001L }
        assertEquals("Recovery old queued", queued.shelfLocation)
        assertEquals(2, queued.totalCount)
        assertEquals("legacy note", queued.operatorNotes)
        assertEquals("UNCERTAIN", queued.syncStatus)
        assertNull(queued.syncConnectionId)
        assertEquals(0L, queued.syncRevision)
        assertNull(queued.syncRecipientLabel)
        assertNull(queued.lastSyncedAt)
        val queuedHistory = checkNotNull(dao.getSessionWithUncertainty(1001L)).uncertainRecipients.single()
        assertEquals("<unknown>", queuedHistory.connectionKey)
        assertNull(queuedHistory.recipientLabel)
        assertEquals(photo.absolutePath, queued.photoPath)
        assertArrayEquals(photoBytes, photo.readBytes())
        val failed = rows.single { it.id == 1002L }
        assertEquals(3, failed.totalCount)
        assertEquals("UNCERTAIN", failed.syncStatus)
        assertNull(failed.lastSyncedAt)
        assertEquals("<unknown>", checkNotNull(dao.getSessionWithUncertainty(1002L)).uncertainRecipients.single().connectionKey)
        val synced = rows.single { it.id == 1003L }
        assertEquals(1, synced.totalCount)
        assertEquals("SYNCED", synced.syncStatus)
        assertEquals(15L, synced.lastSyncedAt)
        assertTrue(checkNotNull(dao.getSessionWithUncertainty(1003L)).uncertainRecipients.isEmpty())
        val scan = dao.getRecordsForSession(1001L).single()
        assertEquals(2001L, scan.id)
        assertEquals(1f, scan.x1, 0f)
        assertEquals(2f, scan.y1, 0f)
        assertEquals(3f, scan.x2, 0f)
        assertEquals(4f, scan.y2, 0f)
        assertEquals(.9f, scan.confidence, 0f)
        assertEquals(product.barcode, scan.skuId)
        assertArrayEquals(byteArrayOf(1, 2, 3), scan.embeddingBlob)
        assertEquals(product, db.productCatalogDao().getByBarcode(product.barcode))
        assertTrue(dao.getPendingSyncSessions().isEmpty())
        if (postUpgrade) {
            val next = rows.single { it.id == 1004L }
            assertEquals("Recovery post-upgrade", next.shelfLocation)
            assertEquals(9, next.totalCount)
            assertEquals("UNCERTAIN", next.syncStatus)
            assertEquals("fixture-connection", next.syncConnectionId)
            assertEquals(6L, next.syncRevision)
            assertEquals("https://example.invalid (GENERIC_WEBHOOK) #fixture", next.syncRecipientLabel)
            val retained = checkNotNull(dao.getSessionWithUncertainty(1004L)).uncertainRecipients.single()
            assertEquals("fixture-connection", retained.connectionKey)
            assertEquals(next.syncRecipientLabel, retained.recipientLabel)
        }
    }

    @Test fun migrateAndSaveInFirstBuild() = runBlocking {
        requireVersion(13)
        verifyMigratedRows(postUpgrade = false)
        db.inventoryDao().insertSession(InventorySessionEntity(
            id = 1004L, timestamp = 20L, shelfLocation = "Recovery post-upgrade", totalCount = 9,
            operatorNotes = "new record", mode = "SNAP_AND_VERIFY", syncStatus = "QUEUED",
            syncConnectionId = "fixture-connection", syncRevision = 4L,
            syncRecipientLabel = "https://example.invalid (GENERIC_WEBHOOK) #fixture"
        ))
        assertEquals(1, db.inventoryDao().claimQueuedSync(1004L, "fixture-connection",
            "https://example.invalid (GENERIC_WEBHOOK) #fixture", 4L))
        assertEquals(1, db.inventoryDao().finishBoundSync(1004L, "fixture-connection", 5L, "UNCERTAIN", null))
        verifyMigratedRows(postUpgrade = true)
        Log.i("ShelfPulseRecoveryQA", "recovery_schema7_first_build_verified")
        Unit
    }

    @Test fun verifyRetainedDataInHigherVersionBuild() = runBlocking {
        requireVersion(14)
        verifyMigratedRows(postUpgrade = true)
        Log.i("ShelfPulseRecoveryQA", "recovery_higher_version_same_data_verified")
        Unit
    }
}
