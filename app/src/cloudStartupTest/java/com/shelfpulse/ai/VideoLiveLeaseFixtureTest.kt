package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Actual independent Activity tasks and JNI tracker, with an explicitly held
 * synthetic Video ownership token (not playback or physical split-screen).
 * Holding the lease rather than racing a short MP4 makes denial reproducible.
 */
@RunWith(AndroidJUnit4::class)
class VideoLiveLeaseFixtureTest {
    @Test fun activeVideoLeaseBlocksOtherWindowUntilExplicitLiveRetry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.shelfpulse.ai.emulator")
        val app = context.applicationContext as ShelfPulseApplication
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val locales = LocaleList.forLanguageTags(language)
        checkNotNull(context.getSystemService(LocaleManager::class.java)).applicationLocales = locales
        val localized = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocales(locales) }
        )
        val device = UiDevice.getInstance(instrumentation)
        fun text(id: Int) = By.text(localized.getString(id)).pkg(context.packageName)
        fun desc(id: Int) = By.desc(localized.getString(id)).pkg(context.packageName)
        fun await(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error("Timed out: $label")
        }
        fun retryButton(expectedEnabled: Boolean): androidx.test.uiautomator.UiObject2 {
            val deadline = SystemClock.uptimeMillis() + 15_000
            var observed = "no matching label"
            while (SystemClock.uptimeMillis() < deadline) {
                var node = device.findObject(text(R.string.live_video_tracker_retry))
                val chain = mutableListOf<String>()
                while (node != null) {
                    chain += "${node.className}(enabled=${node.isEnabled}, clickable=${node.isClickable}, visible=${!node.visibleBounds.isEmpty})"
                    // Compose may expose an enabled Text child inside a disabled
                    // Material Button. Assert on the actual action semantics.
                    if (node.className == "android.widget.Button" || node.isClickable) {
                        if (!node.visibleBounds.isEmpty && node.isEnabled == expectedEnabled &&
                            (!expectedEnabled || node.isClickable)) return node
                        break
                    }
                    node = node.parent
                }
                if (chain.isNotEmpty()) observed = chain.joinToString(" > ")
                SystemClock.sleep(100)
            }
            error("Retry action expected enabled=$expectedEnabled; accessibility chain=$observed")
        }
        fun launchTask() = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        ) as MainActivity
        val engine = app.nativeEngine
        val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        var first: MainActivity? = null
        var second: MainActivity? = null
        var lease: Long? = null
        try {
            val source = launchTask()
            first = source
            check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
            check(engine.modelReady.value)
            val detector = requireNotNull(engine.detectorEpoch())
            val sessionsBefore = runBlocking { withTimeout(5_000) { app.repository.allSessions.first() } }

            // Deterministic pre-observed-lease race. Hold the actual native
            // monitor while Main admits a synthetic independent Live owner,
            // then release Video before any queued Default worker can win it.
            val race = requireNotNull(engine.claimVideoTracker(detector) { true })
            lease = race
            val probeOwner = object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
            lateinit var probe: LiveScanViewModel
            instrumentation.runOnMainSync {
                probe = ViewModelProvider(probeOwner, viewModelFactory {
                    initializer { LiveScanViewModel(engine, app.repository) }
                })[LiveScanViewModel::class.java]
            }
            try {
                check(engine.runForModelEpoch(race) {
                    instrumentation.runOnMainSync {
                        probe.setLiveScreenEligible(Any(), true)
                        probe.admitInitialLiveOwner()
                        check(probe.waitingForVideo.value && !probe.recoveringOwner.value) {
                            "Observed Video lease did not synchronously latch explicit retry"
                        }
                    }
                    // Reentrant exact release while the monitor is still held.
                    engine.releaseVideoTracker(race)
                    true
                } == true)
                lease = null
                instrumentation.runOnMainSync { probe.admitInitialLiveOwner() }
                check(probe.waitingForVideo.value && !probe.recoveringOwner.value && probe.captureModelEpoch() == null)
                check(engine.modelEpoch() == race && engine.detectorEpoch() == detector)
                Log.i("ShelfPulseLeaseQA", "lease_race=$language observed_release_before_worker_no_auto_claim_verified")
            } finally { instrumentation.runOnMainSync { probeOwner.viewModelStore.clear() } }

            val active = requireNotNull(engine.claimVideoTracker(detector) { true })
            lease = active
            check(engine.activeVideoTrackerEpoch.value == active)
            check(engine.runForModelEpoch(active) {
                engine.detectBitmapOrNull(bitmap, 0.30f, 0.45f, enableTracking = true, targetSize = 320) != null
            } == true)
            val target = launchTask()
            second = target
            check(source !== target && source.taskId != target.taskId)
            lateinit var live: LiveScanViewModel
            instrumentation.runOnMainSync {
                check(!source.isDestroyed)
                live = ViewModelProvider(target)[LiveScanViewModel::class.java]
            }
            check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 30_000))
            checkNotNull(device.wait(Until.findObject(text(R.string.tab_live_scan)), 15_000)).click()
            await("Live claim explicitly blocked") { live.waitingForVideo.value && !live.recoveringOwner.value }
            check(device.wait(Until.hasObject(text(R.string.live_video_tracker_busy)), 15_000))
            check(!retryButton(false).isEnabled) { "Live Retry action remained enabled while Video owns tracker" }
            check(live.captureModelEpoch() == null && !live.uiState.value.canSaveLiveResult)
            check(engine.activeVideoTrackerEpoch.value == active && engine.modelEpoch() == active)
            check(engine.detectorEpoch() == detector)
            check(engine.runForModelEpoch(active) {
                engine.detectBitmapOrNull(bitmap, 0.30f, 0.45f, enableTracking = true, targetSize = 320) != null
            } == true)
            engine.releaseVideoTracker(active - 1)
            check(engine.activeVideoTrackerEpoch.value == active)
            engine.releaseVideoTracker(active)
            lease = null
            check(device.wait(Until.hasObject(text(R.string.live_video_tracker_released)), 15_000))
            check(retryButton(true).isEnabled) { "Live Retry action did not enable after exact lease release" }
            // Force lifecycle/navigation reconciliation without clicking Retry.
            checkNotNull(device.wait(Until.findObject(text(R.string.tab_snap_verify)), 10_000)).click()
            check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 10_000))
            checkNotNull(device.wait(Until.findObject(text(R.string.tab_live_scan)), 10_000)).click()
            check(device.wait(Until.hasObject(text(R.string.live_video_tracker_released)), 10_000))
            check(live.waitingForVideo.value && live.captureModelEpoch() == null)
            check(engine.modelEpoch() == active)
            retryButton(true).click()
            await("explicit recovery acquires new Live owner") { live.captureModelEpoch() != null }
            val newEpoch = requireNotNull(live.captureModelEpoch())
            check(newEpoch != active && engine.modelEpoch() == newEpoch)
            check(engine.detectorEpoch() == detector && engine.activeVideoTrackerEpoch.value == null)
            check(!live.waitingForVideo.value)
            check(engine.runForModelEpoch(active) { false } == null)
            check(runBlocking { withTimeout(5_000) { app.repository.allSessions.first() } } == sessionsBefore)
            Log.i("ShelfPulseLeaseQA", "lease=$language distinct_tasks_native_tracker_guard_explicit_retry_verified")
        } finally {
            lease?.let(engine::releaseVideoTracker)
            instrumentation.runOnMainSync {
                second?.finishAndRemoveTask()
                first?.finishAndRemoveTask()
            }
            bitmap.recycle()
        }
    }
}
