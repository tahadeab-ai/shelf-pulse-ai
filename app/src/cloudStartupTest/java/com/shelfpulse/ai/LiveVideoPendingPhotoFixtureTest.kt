package com.shelfpulse.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.backup.RoomPortableInventoryCapture
import com.shelfpulse.ai.data.backup.CapturedInventoryRows
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.repository.processCatalogWriteFence
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditUiState
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.UUID

/**
 * Actual public Live and Video save/capture publication test on isolated Room/private files.
 * Live processes a synthetic native frame; Video starts from a synthetic completed review.
 * No real camera, video accuracy, installed inventory, or network send is exercised.
 */
@RunWith(AndroidJUnit4::class)
class LiveVideoPendingPhotoFixtureTest {
    @Test fun liveAndVideoCaptureWaitUntilConfirmedPhotoLinkSettles(): Unit = runBlocking(Dispatchers.IO) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "live-video-fence-qa-").toFile()
        val engine = (app.applicationContext as ShelfPulseApplication).nativeEngine
        try {
            val param = File(root, "model.ncnn.param")
            val bin = File(root, "model.ncnn.bin")
            for (file in listOf(param, bin)) {
                app.assets.open("models/${file.name}").use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
            }
            check(engine.initialize(param.absolutePath, bin.absolutePath, useGpu = false))
            verifyMode(app, engine, root, "LIVE_SCAN")
            verifyMode(app, engine, root, "VIDEO_AUDIT")
        } finally {
            engine.release()
            root.deleteRecursively()
        }
    }

    private suspend fun verifyMode(app: Context, engine: ShelfPulseNativeEngine, root: File, mode: String): Unit = coroutineScope {
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val files = File(root, mode).apply { check(mkdir()) }
        val photoContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
        }
        val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val repository = InventoryRepository(db.inventoryDao(), db.productCatalogDao())
        val vmOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val barcode = "fixture-$mode-${UUID.randomUUID()}"
        val location = "QA pending photo $mode"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Long>()
        var admitted = false
        var records = 0
        var captureJob: Deferred<CapturedInventoryRows>? = null
        val catalogHold = async(Dispatchers.IO) {
            processCatalogWriteFence.commit(barcode, processCatalogWriteFence.confirm()) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            withTimeout(5_000) { entered.await() }
            if (mode == "LIVE_SCAN") {
                val live = withContext(Dispatchers.Main) {
                    ViewModelProvider(vmOwner, viewModelFactory {
                        initializer { LiveScanViewModel(engine, repository) }
                    })[LiveScanViewModel::class.java].also {
                        it.setLiveScreenEligible(Any(), true)
                        it.admitInitialLiveOwner()
                    }
                }
                val epoch = withTimeout(15_000) {
                    var admittedEpoch = live.captureModelEpoch()
                    while (admittedEpoch == null) {
                        delay(50)
                        admittedEpoch = live.captureModelEpoch()
                    }
                    requireNotNull(admittedEpoch)
                }
                val pixels = ByteBuffer.allocateDirect(320 * 320 * 4).apply {
                    repeat(320 * 320) {
                        put(0x70.toByte()); put(0x70.toByte()); put(0x70.toByte()); put(0xff.toByte())
                    }
                    rewind()
                }
                live.processRgbaFrame(pixels, 320, 320, 1280, 0, epoch)
                check(live.uiState.value.canSaveLiveResult)
                withContext(Dispatchers.Main) {
                    live.updateCapturedBitmap(bitmap)
                    live.linkSku(barcode, "Synthetic Live review", "", 1, 1.0)
                    records = live.uiState.value.activeDetections.size
                    admitted = live.saveSession(location, "", context = photoContext) { saved.complete(it) }
                    check(admitted)
                }
            } else {
                withContext(Dispatchers.Main) {
                    val video = ViewModelProvider(vmOwner, viewModelFactory {
                        initializer { VideoAuditViewModel(engine, repository) }
                    })[VideoAuditViewModel::class.java]
                    @Suppress("UNCHECKED_CAST")
                    val state = VideoAuditViewModel::class.java.getDeclaredField("_uiState")
                        .apply { isAccessible = true }.get(video) as MutableStateFlow<VideoAuditUiState>
                    val syntheticRecord = ShelfScanRecord(sessionId = 0, x1 = 0.1f, y1 = 0.1f,
                        x2 = 0.6f, y2 = 0.6f, confidence = 0.9f, classId = 0, trackId = 1, isManual = false)
                    // Exact save/UI admission; this is not a detector or tracker accuracy test.
                    state.value = VideoAuditUiState(generation = 1L, totalFrames = 1, currentFrame = 1,
                        auditStatus = VideoAuditStatus.COMPLETE, verifiedRecords = listOf(syntheticRecord),
                        uniqueTrackedCount = 1, currentPreviewBitmap = bitmap)
                    video.linkSku(barcode, "Synthetic Video review", "", 1, 1.0)
                    records = 1
                    admitted = video.saveSession(location, "", context = photoContext) { saved.complete(it) }
                    check(admitted)
                }
            }
            val dao = db.portableInventoryDao()
            val pending = withTimeout(10_000) {
                var row = dao.captureSessions().singleOrNull()
                while (row == null) { delay(25); row = dao.captureSessions().singleOrNull() }
                requireNotNull(row)
            }
            assertEquals(mode, pending.mode)
            assertEquals(location, pending.shelfLocation)
            assertNull(pending.photoPath)
            assertEquals(records.toLong(), dao.countRestoreRecords())
            assertFalse(saved.isCompleted)
            assertFalse(File(files, "session_photos/session_${pending.id}.jpg").exists())

            // The actual Room row is committed while its catalog/photo segment waits.
            // A capture using the same shared fence must remain suspended.
            val capture = async(start = CoroutineStart.UNDISPATCHED) {
                RoomPortableInventoryCapture(db).captureRows()
            }
            captureJob = capture
            assertFalse("$mode capture must wait for pending photo",
                withTimeoutOrNull(1_000) { capture.await(); true } ?: false)
            assertFalse(capture.isCompleted)
            assertNull(withTimeout(3_000) { dao.captureSessions().single() }.photoPath)
            release.complete(Unit)
            assertTrue(withTimeout(5_000) { catalogHold.await() })
            val id = withTimeout(10_000) { saved.await() }
            assertEquals(pending.id, id)
            val snapshot = withTimeout(10_000) { capture.await() }
            assertTrue(snapshot.sessions.single().hasPhoto)
            assertEquals(records, snapshot.records.size)
            assertTrue(snapshot.records.all { it.sessionId == id })
            val photo = File(requireNotNull(snapshot.sourcePhotos[id]))
            assertEquals(File(files, "session_photos/session_${id}.jpg").canonicalFile, photo.canonicalFile)
            val decoded = requireNotNull(BitmapFactory.decodeFile(photo.absolutePath))
            try {
                assertEquals(bitmap.width, decoded.width)
                assertEquals(bitmap.height, decoded.height)
            } finally { decoded.recycle() }
            assertTrue(db.inventoryDao().getPendingSyncSessions().isEmpty())
            assertEquals(1L, dao.countRestoreSessions())
            Log.i("ShelfPulsePublicationQA", "${mode.lowercase()}_pending_photo_capture_fence_verified")
            Unit
        } finally {
            withContext(NonCancellable) {
                release.complete(Unit)
                withTimeoutOrNull(10_000) { catalogHold.await() }
                if (admitted) withTimeoutOrNull(10_000) { saved.await() }
                captureJob?.cancelAndJoin()
                withContext(Dispatchers.Main) { vmOwner.viewModelStore.clear() }
                bitmap.recycle()
                db.close()
            }
        }
    }
}
