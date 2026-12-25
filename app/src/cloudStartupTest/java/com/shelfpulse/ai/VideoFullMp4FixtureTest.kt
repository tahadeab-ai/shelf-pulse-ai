package com.shelfpulse.ai

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.nativebridge.ModelAssetValidator
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real production MediaMetadataRetriever and NCNN CPU tracker, using pinned
 * repository MP4 bytes and an isolated Room DB. No synthetic Video lease,
 * fake detector, reflected UI state, real camera, or count-accuracy claim.
 * Cancellation is deterministically exercised before the queued native
 * claim; full long-clip completion is a separate real decoding run.
 */
@RunWith(AndroidJUnit4::class)
class VideoFullMp4FixtureTest {
    @Test fun queuedCancelAndFullLongMp4ReleaseActualTrackerWithoutSaving(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(!SyncPreferences(app).readState().config.enabled)
        val short = File(app.cacheDir, "synthetic-short.mp4")
        val long = File(app.cacheDir, "synthetic-long.mp4")
        check(short.isFile && short.length() > 0 && long.isFile && long.length() > 0)
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val repo = InventoryRepository(db.inventoryDao(), db.productCatalogDao())
        val engine = app.nativeEngine
        val videoOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val liveOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        lateinit var video: VideoAuditViewModel
        var videoForCleanup: VideoAuditViewModel? = null
        lateinit var live: LiveScanViewModel
        suspend fun await(label: String, timeoutMs: Long = 25_000, predicate: () -> Boolean) {
            try {
                withTimeout(timeoutMs) { while (!predicate()) delay(50) }
            } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("Timed out: $label", failure)
            }
        }
        suspend fun assertNoWrites() {
            val dao = db.portableInventoryDao()
            assertEquals(0L, dao.countRestoreSessions())
            assertEquals(0L, dao.countRestoreRecords())
            assertEquals(0L, dao.countRestoreCatalog())
            assertEquals(0L, dao.countRestoreUncertainties())
            assertTrue(repo.getPendingSyncSessions().isEmpty())
        }
        try {
            val model = ModelAssetValidator.prepareModels(app)
            check(model.isReady)
            check(engine.initialize(requireNotNull(model.paramPath), requireNotNull(model.binPath), useGpu = false))
            val detector = requireNotNull(engine.detectorEpoch())
            val initial = requireNotNull(engine.modelEpoch())
            assertNull(engine.activeVideoTrackerEpoch.value)
            instrumentation.runOnMainSync {
                video = ViewModelProvider(videoOwner, viewModelFactory {
                    initializer { VideoAuditViewModel(engine, repo) }
                })[VideoAuditViewModel::class.java]
                videoForCleanup = video
                live = ViewModelProvider(liveOwner, viewModelFactory {
                    initializer { LiveScanViewModel(engine, repo) }
                })[LiveScanViewModel::class.java]
                video.setVideoUri(app, Uri.fromFile(short))
            }
            await("short MP4 metadata") { video.uiState.value.canStart }
            val shortFrames = video.uiState.value.totalFrames
            check(shortFrames > 0 && video.uiState.value.videoDurationMs > 0)
            // Actual VM start and cancel while the existing native monitor is
            // held: the queued Video claim cannot acquire or reset the tracker.
            check(engine.runForModelEpoch(initial) {
                instrumentation.runOnMainSync {
                    video.startAudit(app)
                    check(video.uiState.value.isAuditing)
                    check(!video.saveSession("Unconfirmed running fixture", ""))
                    video.cancelAudit()
                    check(video.uiState.value.auditStatus == VideoAuditStatus.CANCELLED)
                }
                true
            } == true)
            withTimeout(15_000) { video.awaitRetiredAudit() }
            assertEquals(VideoAuditStatus.CANCELLED, video.uiState.value.auditStatus)
            assertEquals(0, video.uiState.value.currentFrame)
            assertFalse(video.uiState.value.canSave)
            assertTrue(video.uiState.value.verifiedRecords.isEmpty())
            assertEquals(initial, engine.modelEpoch())
            assertEquals(detector, engine.detectorEpoch())
            assertNull(engine.activeVideoTrackerEpoch.value)
            instrumentation.runOnMainSync {
                check(!video.saveSession("Unconfirmed cancelled fixture", ""))
                video.setVideoUri(app, Uri.fromFile(long))
            }
            assertNoWrites()
            Log.i("ShelfPulseFullVideoQA", "actual_mp4_queued_cancel_no_claim_no_save_verified")

            await("long MP4 metadata") { video.uiState.value.canStart }
            val scheduled = video.uiState.value.totalFrames
            assertTrue(scheduled > shortFrames)
            assertTrue(video.uiState.value.videoDurationMs > 0)
            instrumentation.runOnMainSync {
                video.startAudit(app)
                check(video.uiState.value.isAuditing)
                check(!video.saveSession("Unconfirmed running long fixture", ""))
            }
            await("all scheduled long MP4 samples", 120_000) { !video.uiState.value.isAuditing }
            withTimeout(15_000) { video.awaitRetiredAudit() }
            val completed = video.uiState.value
            assertEquals(VideoAuditStatus.COMPLETE, completed.auditStatus)
            assertEquals(scheduled, completed.currentFrame)
            assertEquals(scheduled, completed.totalFrames)
            assertTrue(completed.canSave && completed.canCommitReview)
            assertEquals(completed.uniqueTrackedCount, completed.verifiedRecords.size)
            assertTrue(completed.verifiedRecords.all { it.trackId > 0 })
            val preview = requireNotNull(completed.currentPreviewBitmap)
            assertTrue(preview.width > 0 && preview.height > 0)
            assertTrue(completed.telemetry.inferenceLatencyMs.isFinite())
            val videoEpoch = requireNotNull(engine.modelEpoch())
            assertNotEquals(initial, videoEpoch)
            assertEquals(detector, engine.detectorEpoch())
            assertNull(engine.activeVideoTrackerEpoch.value)
            assertTrue(video.savingDrafts.value.isEmpty())
            assertNoWrites()

            // Complete audit releases its exact lease; a separate real Live
            // owner can then acquire a fresh tracker without altering the
            // completed review or automatically writing any inventory.
            instrumentation.runOnMainSync {
                live.setLiveScreenEligible(Any(), true)
                live.admitInitialLiveOwner()
            }
            await("Live owner after completed Video release") { live.captureModelEpoch() != null }
            val liveEpoch = requireNotNull(live.captureModelEpoch())
            assertNotEquals(videoEpoch, liveEpoch)
            assertEquals(detector, engine.detectorEpoch())
            assertEquals(completed, video.uiState.value)
            assertNoWrites()
            Log.i("ShelfPulseFullVideoQA", "actual_mp4_full_long_completion_release_live_no_implicit_save_verified samples=$scheduled")
        } finally {
            videoForCleanup?.let { vm ->
                instrumentation.runOnMainSync { vm.cancelAudit() }
                withTimeout(20_000) { vm.awaitRetiredAudit() }
            }
            instrumentation.runOnMainSync {
                videoOwner.viewModelStore.clear()
                liveOwner.viewModelStore.clear()
            }
            engine.release()
            db.close()
        }
        Unit
    }
}
