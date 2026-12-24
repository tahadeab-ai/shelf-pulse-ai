package com.shelfpulse.ai

import android.content.Context
import androidx.room.Room
import com.shelfpulse.ai.data.backup.*
import com.shelfpulse.ai.data.db.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** Isolated actual Android Room and JCA fixture, never the installed inventory. */
internal object PortableInventoryAndroidFixture {
    suspend fun verify(app: Context) = withContext(Dispatchers.IO) {
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "portable-qa-").toFile()
        val sourceFiles = File(root, "source-files").apply { mkdir() }
        val targetFiles = File(root, "target-files").apply { mkdir() }
        val stage = File(root, "staging").apply { mkdir() }
        val source = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val passphrase = "عبارة مرور اختبارية آمنة".toCharArray()
        try {
            // Synthetic bytes, not a real user's photo. Test retention exactly.
            val originalPhoto = byteArrayOf(1, 8, 9, 7, 3, 5)
            val photo = File(sourceFiles, "session_photos/session_12.jpg").apply {
                check(parentFile!!.mkdir())
                writeBytes(originalPhoto)
            }
            val dao = source.portableInventoryDao()
            dao.insertRestoreSession(InventorySessionEntity(
                id = 12, timestamp = 42, shelfLocation = "رف المياه", totalCount = 2,
                operatorNotes = "جرد تجريبي", mode = "SNAP", rawBoxCount = 3, mergedBoxCount = 2,
                tileCount = 1, durationMs = 17, barcode = "1234", productName = "ماء",
                expectedStock = 4, unitPrice = 3.5, depthMultiplier = 2, photoPath = photo.absolutePath,
                syncStatus = "HELD", syncConnectionId = "fixture-binding", syncRecipientLabel = "fixture-recipient"
            ))
            dao.insertRestoreSession(InventorySessionEntity(
                id = 21, timestamp = 43, shelfLocation = "رف فارغ", totalCount = 0,
                operatorNotes = "", mode = "SNAP"
            ))
            val embedding = byteArrayOf(7, 1, 9)
            dao.insertRestoreRecords(listOf(ShelfScanRecordEntity(
                id = 32, sessionId = 12, x1 = .1f, y1 = .2f, x2 = .5f, y2 = .6f,
                confidence = .7f, classId = 3, trackId = 4, isManual = true,
                skuId = "1234", embeddingBlob = embedding
            )))
            dao.insertRestoreCatalog(listOf(ProductCatalogEntity("1234", "ماء", "علامة", 4, 3.5, 44)))
            dao.insertRestoreUncertainty(SyncUncertainRecipientEntity(12, "fixture-private-key", "fixture-private-label"))

            // Simulate previously deleted local IDs and a stale History/worker
            // handle. Imported archive IDs must not resurrect those identities.
            val targetDao = target.portableInventoryDao()
            targetDao.insertRestoreSession(InventorySessionEntity(
                id = 12, timestamp = 7, shelfLocation = "Deleted old fixture", totalCount = 1,
                operatorNotes = "", mode = "SNAP", syncStatus = "UNCERTAIN"
            ))
            targetDao.insertRestoreSession(InventorySessionEntity(
                id = 21, timestamp = 8, shelfLocation = "Deleted held fixture", totalCount = 1,
                operatorNotes = "", mode = "SNAP", syncStatus = "HELD"
            ))
            targetDao.insertRestoreRecords(listOf(ShelfScanRecordEntity(
                id = 32, sessionId = 12, x1 = .1f, y1 = .2f, x2 = .5f, y2 = .6f,
                confidence = .7f, classId = 3
            )))
            target.inventoryDao().deleteSession(12)
            target.inventoryDao().deleteSession(21)
            assertEquals(0L, targetDao.countRestoreSessions())
            assertEquals(0L, targetDao.countRestoreRecords())

            val captured = RoomPortableInventoryCapture(source).captureRows()
            assertEquals(listOf(12L, 21L), captured.sessions.map { it.id })
            assertTrue(captured.sessions.first().priorDeliveryPossible)
            assertFalse(captured.sessions.last().priorDeliveryPossible)
            assertEquals(mapOf(12L to photo.absolutePath), captured.sourcePhotos)
            val encrypted = RoomPortableInventoryExport(source, sourceFiles, stage).prepare(passphrase).use {
                assertEquals(2, it.sessions)
                assertEquals(1, it.records)
                assertEquals(1, it.catalog)
                assertEquals(1, it.photos)
                ByteArrayOutputStream().also { output -> it.copyTo(output) }.toByteArray()
            }
            val tampered = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            assertTrue(runCatching {
                PortableInventoryImport.prepareInPrivateRoot(stage, ByteArrayInputStream(tampered), passphrase).close()
            }.isFailure)
            assertEquals(0L, target.portableInventoryDao().countRestoreSessions())
            PortableInventoryImport.prepareInPrivateRoot(stage, ByteArrayInputStream(encrypted), passphrase).use { prepared ->
                val restore = RoomPortableInventoryRestore(target, targetFiles)
                assertTrue(runCatching { restore.restoreConfirmed(prepared, false) }.isFailure)
                assertEquals(0L, target.portableInventoryDao().countRestoreSessions())
                val count = restore.restoreConfirmed(prepared, true)
                assertEquals(2, count.sessions)
                assertEquals(1, count.records)
                assertEquals(1, count.catalog)
                assertEquals(1, count.photos)
                val restoredRows = targetDao.captureSessions()
                val firstId = restoredRows.single { it.shelfLocation == "رف المياه" }.id
                val secondId = restoredRows.single { it.shelfLocation == "رف فارغ" }.id
                assertTrue(firstId > 21L && secondId > firstId)
                val first = requireNotNull(target.inventoryDao().getSessionWithUncertainty(firstId))
                val second = requireNotNull(target.inventoryDao().getSessionWithUncertainty(secondId))
                assertNull(target.inventoryDao().getSessionById(12))
                assertNull(target.inventoryDao().getSessionById(21))
                // Stale reviewed state HELD/null/0 would match the restored
                // row if the old ID had been reused; none of these may act.
                assertEquals(0, target.inventoryDao().queueForSync(21, "stale-binding", "stale-recipient", "HELD", null, 0L))
                target.inventoryDao().updatePhotoPath(12, "stale-path")
                target.inventoryDao().deleteSession(12)
                target.inventoryDao().deleteSession(21)
                assertEquals(2L, targetDao.countRestoreSessions())
                assertEquals("HELD", target.inventoryDao().getSessionById(secondId)?.syncStatus)
                assertEquals(first.session.photoPath, target.inventoryDao().getSessionById(firstId)?.photoPath)
                assertEquals("رف المياه", first.session.shelfLocation)
                assertEquals(2, first.session.depthMultiplier)
                assertEquals("UNCERTAIN", first.session.syncStatus)
                assertEquals("HELD", second.session.syncStatus)
                assertNull(first.session.syncConnectionId)
                assertNull(first.session.syncRecipientLabel)
                assertNull(first.session.lastSyncedAt)
                assertEquals(0L, first.session.syncRevision)
                assertEquals(UNKNOWN_SYNC_CONNECTION, first.uncertainRecipients.single().connectionKey)
                assertNull(first.uncertainRecipients.single().recipientLabel)
                assertEquals(firstId, first.uncertainRecipients.single().sessionId)
                assertTrue(second.uncertainRecipients.isEmpty())
                val newPhoto = File(requireNotNull(first.session.photoPath))
                assertTrue(newPhoto.toPath().startsWith(targetFiles.toPath()))
                assertArrayEquals(originalPhoto, newPhoto.readBytes())
                assertEquals("session_${firstId}.jpg", newPhoto.name)
                val record = target.inventoryDao().getRecordsForSession(firstId).single()
                assertTrue(record.id > 32L)
                assertEquals(firstId, record.sessionId)
                assertTrue(target.inventoryDao().getRecordsForSession(12).isEmpty())
                assertEquals(.1f, record.x1, 0f)
                assertEquals(.2f, record.y1, 0f)
                assertEquals(.5f, record.x2, 0f)
                assertEquals(.6f, record.y2, 0f)
                assertEquals(.7f, record.confidence, 0f)
                assertEquals(4, record.trackId)
                assertTrue(record.isManual)
                assertArrayEquals(embedding, record.embeddingBlob)
                assertEquals("ماء", target.portableInventoryDao().captureCatalog().single().name)
                assertTrue(runCatching { restore.restoreConfirmed(prepared, true) }.isFailure)
                assertEquals(2L, target.portableInventoryDao().countRestoreSessions())
                assertArrayEquals(originalPhoto, newPhoto.readBytes())
                assertTrue(target.inventoryDao().getPendingSyncSessions().isEmpty())
                // Fresh photo naming remains readable through a later encrypted export.
                RoomPortableInventoryExport(target, targetFiles, stage).prepare(passphrase).use {
                    assertEquals(1, it.photos)
                }
                android.util.Log.i("ShelfPulseSyncQA", "portable_restore_fresh_local_identity_verified")
            }
            assertArrayEquals(originalPhoto, photo.readBytes())
            // Existing capture row with missing photo must fail export entirely.
            check(photo.delete())
            assertTrue(runCatching {
                RoomPortableInventoryExport(source, sourceFiles, stage).prepare(passphrase).close()
            }.isFailure)
            assertEquals(2L, source.portableInventoryDao().countRestoreSessions())
            android.util.Log.i("ShelfPulseSyncQA", "portable_inventory_roundtrip_verified")
        } finally {
            passphrase.fill('\u0000')
            source.close()
            target.close()
            check(root.deleteRecursively())
        }
    }
}
