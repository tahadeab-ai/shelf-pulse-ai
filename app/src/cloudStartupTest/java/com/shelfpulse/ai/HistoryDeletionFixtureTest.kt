package com.shelfpulse.ai

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.backup.RoomPortableInventoryCapture
import com.shelfpulse.ai.data.backup.RoomPortableInventoryExport
import com.shelfpulse.ai.data.backup.RoomPortableInventoryRestore
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assert.*
import java.io.File
import java.nio.file.Files

/** Isolated synthetic Room/filesystem fixture. Never touches installed inventory. */
internal object HistoryDeletionAndroidFixture {
    suspend fun verify(app: Context) = withContext(Dispatchers.IO) {
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "history-delete-qa-").toFile()
        val files = File(root, "files").apply { check(mkdir()) }
        val stage = File(root, "staging").apply { check(mkdir()) }
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val repository = InventoryRepository(db.inventoryDao(), db.productCatalogDao(), db, files)
        val passphrase = "fixture-password-only".toCharArray()
        val bytes = byteArrayOf(9, 2, 1, 7)
        try {
            suspend fun insert(id: Long, path: String? = null) {
                assertEquals(id, repository.saveSession(
                    InventorySession(id = id, timestamp = id, shelfLocation = "Synthetic shelf", totalCount = 1, photoPath = path),
                    listOf(ShelfScanRecord(sessionId = id, x1 = .1f, y1 = .2f, x2 = .5f, y2 = .6f, confidence = .9f, classId = 0))
                ))
            }
            fun photo(id: Long): File = File(files, "session_photos/session_${id}.jpg").apply {
                parentFile!!.mkdirs(); writeBytes(bytes)
            }
            suspend fun verifyBackup(expectedSessions: Int, expectedPhotos: Int) {
                RoomPortableInventoryExport(db, files, stage).prepare(passphrase).use {
                    assertEquals(expectedSessions, it.sessions)
                    assertEquals(expectedSessions, it.records)
                    assertEquals(expectedPhotos, it.photos)
                }
            }

            val protected = photo(11)
            val retained = photo(12)
            insert(11, protected.absolutePath)
            insert(12, retained.absolutePath)
            verifyBackup(2, 2)
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fixture_refuse_delete BEFORE DELETE ON inventory_sessions " +
                    "WHEN OLD.id = 11 BEGIN SELECT RAISE(ABORT, 'fixture injected failure'); END"
            )
            assertTrue(runCatching { repository.deleteSession(11) }.isFailure)
            assertNotNull(repository.getSessionById(11))
            assertEquals(1, repository.getRecordsForSession(11).size)
            assertArrayEquals(bytes, protected.readBytes())
            verifyBackup(2, 2)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_refuse_delete")

            // A shared exact path must not be removed when its own row is deleted.
            // This deliberately inconsistent synthetic link is not backup-valid
            // for row 13 and is removed before the next backup.
            insert(13, protected.absolutePath)
            repository.deleteSession(11)
            assertNull(repository.getSessionById(11))
            assertTrue(repository.getRecordsForSession(11).isEmpty())
            assertArrayEquals(bytes, protected.readBytes())
            repository.deleteSession(13)
            repository.reconcileUnreferencedSessionPhotos()
            assertFalse(protected.exists())
            assertArrayEquals(bytes, retained.readBytes())
            verifyBackup(1, 1)

            // Represent the safe state after DB commit with filesystem cleanup
            // interrupted (no process-death claim): repository with no root
            // still commits deletion and conservatively retains the file.
            val interrupted = photo(20)
            insert(20, interrupted.absolutePath)
            InventoryRepository(db.inventoryDao(), db.productCatalogDao()).deleteSession(20)
            assertNull(repository.getSessionById(20))
            assertArrayEquals(bytes, interrupted.readBytes())
            verifyBackup(1, 1)
            val foreign = File(files, "session_photos/unknown.jpg").apply { writeBytes(bytes) }
            repository.reconcileUnreferencedSessionPhotos()
            assertFalse(interrupted.exists())
            assertArrayEquals(bytes, foreign.readBytes())
            assertArrayEquals(bytes, retained.readBytes())

            val restored = File(files, "portable_restore_photos/restore-12345678-1234-1234-1234-123456789abc/session_30.jpg").apply {
                check(parentFile!!.mkdirs()); writeBytes(bytes)
            }
            insert(30, restored.absolutePath)
            verifyBackup(2, 2)
            repository.deleteSession(30)
            assertNull(repository.getSessionById(30))
            assertFalse(restored.exists())
            RoomPortableInventoryRestore(db, files).reconcileUnreferencedPhotos()
            assertArrayEquals(bytes, retained.readBytes())
            assertEquals(mapOf(12L to retained.absolutePath), RoomPortableInventoryCapture(db).captureRows().sourcePhotos)
            verifyBackup(1, 1)
            Log.i("ShelfPulseFixture", "HISTORY_DELETION_DB_FIRST_OK")
        } finally {
            passphrase.fill('\u0000')
            db.close()
            root.deleteRecursively()
        }
    }
}

@RunWith(AndroidJUnit4::class)
class HistoryDeletionFixtureTest {
    @Test fun historyDeletionDatabaseFirst(): Unit = runBlocking(Dispatchers.IO) {
        HistoryDeletionAndroidFixture.verify(InstrumentationRegistry.getInstrumentation().targetContext)
    }
}
