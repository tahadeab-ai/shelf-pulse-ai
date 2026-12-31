package com.shelfpulse.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.repository.processInventorySnapshotFence
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Actual model-free photo draft and Room transaction. All rows are in a new
 * in-memory database and all generated photos live in one fixture-owned root. */
@RunWith(AndroidJUnit4::class)
class SnapReviewMetadataFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun requireFixture() {
        check(BuildConfig.MODEL_FREE && context.packageName == "com.shelfpulse.ai.emulator")
        check(context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null)
        check((context.applicationContext as ShelfPulseApplication).nativeEngine.modelReady.value.not())
        check(File("/proc/self/maps").useLines { lines -> lines.none { it.contains("lib_shelfpulse_native.so") } })
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
        assertTrue(message, condition())
    }

    private fun withFixture(block: (SnapVerifyViewModel, InventoryRepository, ShelfPulseDatabase, Context, File, List<Bitmap>) -> Unit) {
        requireFixture()
        val root = File(context.cacheDir, "snap-metadata-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        val fixtureContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val db = Room.inMemoryDatabaseBuilder(context, ShelfPulseDatabase::class.java).build()
        val repository = InventoryRepository(db.inventoryDao(), db.productCatalogDao(), db, root)
        val engine = ShelfPulseNativeEngine(false) { error("Native model load must not be attempted") }
        val vm = SnapVerifyViewModel(engine, repository, manualOnly = true)
        val photos = listOf(Color.RED, Color.GREEN, Color.BLUE).map { color ->
            Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }
        try {
            block(vm, repository, db, fixtureContext, root, photos)
        } finally {
            // Never delete files or close the private database while a fixture
            // save can still be active. The disposable CI emulator is retired on failure.
            runBlocking { withTimeout(20_000) { vm.savingDrafts.first { it.isEmpty() } } }
            instrumentation.runOnMainSync { vm.reset() }
            photos.forEach { it.recycle() }
            db.close()
            check(root.deleteRecursively())
        }
    }

    @Test fun failedSaveRetainsSameDraftAndSuccessfulRetryClearsMetadata() = withFixture { vm, repository, db, fixtureContext, root, photos ->
        val shelf = "رف A • Shelf 1"
        val notes = "First inspection\nملاحظة خاصة بهذه الصورة"
        var generation = -1L
        instrumentation.runOnMainSync {
            assertTrue(vm.processImportedBitmap(photos[0], vm.captureTicket()))
            generation = vm.uiState.value.generation
            vm.setReviewShelfLocation(generation, shelf)
            vm.setReviewOperatorNotes(generation, notes)
            // Closing/reopening the dialog performs no metadata mutation.
            // The exact owner is the retained photo ViewModel.
            assertEquals(shelf, vm.uiState.value.reviewShelfLocation)
            assertEquals(notes, vm.uiState.value.reviewOperatorNotes)
            // Manual evidence requires a context, so this fixture request fails
            // before repository insertion. It exercises actual save recovery.
            assertTrue(vm.saveSession(expectedGeneration = generation, context = null))
            vm.setReviewOperatorNotes(generation, "late edit during save")
            assertEquals(notes, vm.uiState.value.reviewOperatorNotes)
        }
        waitUntil("expected local save failure") {
            vm.savingDrafts.value.isEmpty() && vm.uiState.value.saveFailed
        }
        assertEquals(generation, vm.uiState.value.generation)
        assertEquals(shelf, vm.uiState.value.reviewShelfLocation)
        assertEquals(notes, vm.uiState.value.reviewOperatorNotes)
        assertEquals(0L, runBlocking { db.portableInventoryDao().countRestoreSessions() })

        val saved = AtomicLong(0)
        instrumentation.runOnMainSync {
            assertTrue(vm.saveSession(expectedGeneration = generation, context = fixtureContext) { saved.set(it) })
        }
        waitUntil("synthetic save did not complete") { saved.get() > 0 && vm.savingDrafts.value.isEmpty() }
        val session = requireNotNull(runBlocking { repository.getSessionById(saved.get()) })
        assertEquals(shelf, session.shelfLocation)
        assertEquals(notes, session.operatorNotes)
        assertEquals(1L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
        val savedPhoto = File(requireNotNull(session.photoPath))
        assertEquals(root.resolve("session_photos").canonicalFile, savedPhoto.parentFile?.canonicalFile)
        assertTrue(savedPhoto.isFile && savedPhoto.length() > 0)
        assertEquals(generation + 1L, vm.uiState.value.generation)
        assertEquals("", vm.uiState.value.reviewShelfLocation)
        assertEquals("", vm.uiState.value.reviewOperatorNotes)
    }

    @Test fun replacedPhotoRejectsOldEditsAndSaveThenPersistsOnlyNewMetadata() = withFixture { vm, repository, db, fixtureContext, _, photos ->
        var oldGeneration = -1L
        var currentGeneration = -1L
        instrumentation.runOnMainSync {
            assertTrue(vm.processImportedBitmap(photos[0], vm.captureTicket()))
            oldGeneration = vm.uiState.value.generation
            vm.setReviewShelfLocation(oldGeneration, "Old shelf")
            vm.setReviewOperatorNotes(oldGeneration, "Old count notes")
            assertTrue(vm.processImportedBitmap(photos[1], vm.captureTicket()))
            currentGeneration = vm.uiState.value.generation
            assertTrue(currentGeneration > oldGeneration)
            assertEquals("", vm.uiState.value.reviewShelfLocation)
            assertEquals("", vm.uiState.value.reviewOperatorNotes)
            assertSame(photos[1], vm.uiState.value.capturedBitmap)
            vm.setReviewShelfLocation(oldGeneration, "stale shelf")
            vm.setReviewOperatorNotes(oldGeneration, "stale notes")
            assertFalse(vm.saveSession(expectedGeneration = oldGeneration, context = fixtureContext) {
                fail("Stale dialog must never complete a save")
            })
            assertTrue(vm.savingDrafts.value.isEmpty())
            assertEquals("", vm.uiState.value.reviewShelfLocation)
            assertEquals("", vm.uiState.value.reviewOperatorNotes)
        }
        assertEquals(0L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
        val saved = AtomicLong(0)
        instrumentation.runOnMainSync {
            assertTrue(vm.saveSession(expectedGeneration = currentGeneration, context = fixtureContext) { saved.set(it) })
        }
        waitUntil("replacement save did not complete") { saved.get() > 0 && vm.savingDrafts.value.isEmpty() }
        val session = requireNotNull(runBlocking { repository.getSessionById(saved.get()) })
        assertEquals("Unspecified Shelf", session.shelfLocation)
        assertEquals("", session.operatorNotes)
        assertEquals(1L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
        instrumentation.runOnMainSync {
            assertTrue(vm.processImportedBitmap(photos[2], vm.captureTicket()))
            val retakeGeneration = vm.uiState.value.generation
            vm.setReviewShelfLocation(retakeGeneration, "Retake shelf")
            vm.setReviewOperatorNotes(retakeGeneration, "Retake notes")
            vm.reset()
            assertEquals("", vm.uiState.value.reviewShelfLocation)
            assertEquals("", vm.uiState.value.reviewOperatorNotes)
            assertNull(vm.uiState.value.capturedBitmap)
            assertFalse(vm.saveSession(expectedGeneration = retakeGeneration, context = fixtureContext))
        }
        assertEquals(1L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
    }
    @Test fun admittedOldSaveCommitsOnlyOldPhotoAndNeverClearsNewDraft() = withFixture { vm, repository, db, fixtureContext, root, photos ->
        val oldReceipt = CompletableDeferred<Long>()
        val newReceipt = CompletableDeferred<Long>()
        val oldShelf = "Old shelf • رف قديم"
        val oldNotes = "Old inspection\nملاحظة الصورة القديمة"
        val newShelf = "New shelf • رف جديد"
        val newNotes = "New inspection\nملاحظة الصورة الجديدة"
        var oldGeneration = -1L
        var newGeneration = -1L

        // Hold the same real admission fence used by confirmed Snap saves.
        // The old save may be scheduled on IO, but cannot commit before the
        // newer photo has been admitted and its metadata typed on Main.
        runBlocking {
            withTimeout(20_000) {
                processInventorySnapshotFence.withStableInventory {
                    instrumentation.runOnMainSync {
                        assertTrue(vm.processImportedBitmap(photos[0], vm.captureTicket()))
                        oldGeneration = vm.uiState.value.generation
                        vm.setReviewShelfLocation(oldGeneration, oldShelf)
                        vm.setReviewOperatorNotes(oldGeneration, oldNotes)
                        assertTrue(vm.saveSession(expectedGeneration = oldGeneration, context = fixtureContext) {
                            oldReceipt.complete(it)
                        })
                        assertEquals(setOf(oldGeneration), vm.savingDrafts.value)
                        assertFalse(oldReceipt.isCompleted)
                        assertTrue(vm.processImportedBitmap(photos[1], vm.captureTicket()))
                        newGeneration = vm.uiState.value.generation
                        assertTrue(newGeneration > oldGeneration)
                        assertEquals("", vm.uiState.value.reviewShelfLocation)
                        assertEquals("", vm.uiState.value.reviewOperatorNotes)
                        vm.setReviewShelfLocation(newGeneration, newShelf)
                        vm.setReviewOperatorNotes(newGeneration, newNotes)
                        assertEquals(newShelf, vm.uiState.value.reviewShelfLocation)
                        assertEquals(newNotes, vm.uiState.value.reviewOperatorNotes)
                        assertSame(photos[1], vm.uiState.value.capturedBitmap)
                        assertEquals(setOf(oldGeneration), vm.savingDrafts.value)
                    }
                    // The isolated database has no earlier inventory, and
                    // the fence is still held: old publication is impossible.
                    assertEquals(0L, db.portableInventoryDao().countRestoreSessions())
                    assertFalse(oldReceipt.isCompleted)
                }
            }
        }

        val oldId = runBlocking {
            withTimeout(20_000) {
                val id = oldReceipt.await()
                vm.savingDrafts.first { oldGeneration !in it }
                id
            }
        }
        val oldRow = requireNotNull(runBlocking { repository.getSessionById(oldId) })
        assertEquals(oldShelf, oldRow.shelfLocation)
        assertEquals(oldNotes, oldRow.operatorNotes)
        assertEquals(0, oldRow.totalCount)
        assertEquals(1L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
        assertSavedPhotoColor(root, oldRow.photoPath, Color.RED)
        val retained = vm.uiState.value
        assertEquals(newGeneration, retained.generation)
        assertSame(photos[1], retained.capturedBitmap)
        assertEquals(newShelf, retained.reviewShelfLocation)
        assertEquals(newNotes, retained.reviewOperatorNotes)
        assertNull(retained.lastSavedSessionId)
        assertFalse(retained.committedEarlierSnapshot)

        // Prove the retained draft is still a valid independent save, not just
        // an unchanged label. Both commits are synthetic and fixture-owned.
        instrumentation.runOnMainSync {
            assertTrue(vm.saveSession(expectedGeneration = newGeneration, context = fixtureContext) {
                newReceipt.complete(it)
            })
        }
        val newId = runBlocking {
            withTimeout(20_000) {
                val id = newReceipt.await()
                vm.savingDrafts.first { it.isEmpty() }
                id
            }
        }
        assertNotEquals(oldId, newId)
        val newRow = requireNotNull(runBlocking { repository.getSessionById(newId) })
        assertEquals(newShelf, newRow.shelfLocation)
        assertEquals(newNotes, newRow.operatorNotes)
        assertSavedPhotoColor(root, newRow.photoPath, Color.GREEN)
        assertEquals(2L, runBlocking { db.portableInventoryDao().countRestoreSessions() })
        assertEquals(newGeneration + 1L, vm.uiState.value.generation)
        assertEquals("", vm.uiState.value.reviewShelfLocation)
        assertEquals("", vm.uiState.value.reviewOperatorNotes)
        assertNull(vm.uiState.value.capturedBitmap)
    }

    private fun assertSavedPhotoColor(root: File, path: String?, expected: Int) {
        val savedPhoto = File(requireNotNull(path))
        assertEquals(root.resolve("session_photos").canonicalFile, savedPhoto.parentFile?.canonicalFile)
        val decoded = requireNotNull(BitmapFactory.decodeFile(savedPhoto.absolutePath))
        try {
            assertEquals(48, decoded.width)
            assertEquals(48, decoded.height)
            val pixel = decoded.getPixel(24, 24)
            // JPEG is lossy; use broad channel bounds for the solid fixtures.
            assertTrue(kotlin.math.abs(Color.red(pixel) - Color.red(expected)) < 25)
            assertTrue(kotlin.math.abs(Color.green(pixel) - Color.green(expected)) < 25)
            assertTrue(kotlin.math.abs(Color.blue(pixel) - Color.blue(expected)) < 25)
        } finally {
            decoded.recycle()
        }
    }

}
