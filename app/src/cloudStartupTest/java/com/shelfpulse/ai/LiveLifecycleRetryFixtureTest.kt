package com.shelfpulse.ai

import android.app.LocaleManager
import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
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

/** Actual app-owned lifecycle and JNI tracker ownership with a held synthetic
 * Video lease. The exact native-callback/UI-publication race is unit-tested
 * separately; this fixture proves real Home/ON_STOP and task re-entry. */
@RunWith(AndroidJUnit4::class)
class LiveLifecycleRetryFixtureTest {
    @Test fun stoppedLiveTaskRequiresExplicitRetryAfterVideoRelease() {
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
        var target: MainActivity? = null
        var lease: Long? = null
        try {
            val activity = launchTask()
            target = activity
            check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
            check(engine.modelReady.value)
            val detector = requireNotNull(engine.detectorEpoch())
            val sessionsBefore = runBlocking { withTimeout(5_000) { app.repository.allSessions.first() } }
            lateinit var live: LiveScanViewModel
            instrumentation.runOnMainSync {
                live = ViewModelProvider(activity)[LiveScanViewModel::class.java]
                check(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
            val active = requireNotNull(engine.claimVideoTracker(detector) { true })
            lease = active
            check(engine.activeVideoTrackerEpoch.value == active)
            check(engine.runForModelEpoch(active) {
                engine.detectBitmapOrNull(bitmap, 0.30f, 0.45f, enableTracking = true, targetSize = 320) != null
            } == true)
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
            // Actual Android Activity/task stop. Release Video only after
            // the same retained Activity reaches CREATED (ON_STOP delivered).
            check(device.pressHome())
            await("real Android task stopped while Video remains active") {
                var stopped = false
                instrumentation.runOnMainSync {
                    stopped = !activity.isDestroyed && activity.lifecycle.currentState == Lifecycle.State.CREATED
                }
                stopped && device.currentPackageName != context.packageName
            }
            check(engine.activeVideoTrackerEpoch.value == active && live.waitingForVideo.value)
            check(!live.recoveringOwner.value && live.captureModelEpoch() == null)
            engine.releaseVideoTracker(active - 1)
            check(engine.activeVideoTrackerEpoch.value == active)
            engine.releaseVideoTracker(active)
            lease = null
            check(engine.modelEpoch() == active && engine.detectorEpoch() == detector)
            val manager = requireNotNull(context.getSystemService(ActivityManager::class.java))
            val task = manager.appTasks.single { it.taskInfo.taskId == activity.taskId }
            task.moveToFront()
            await("same Android task resumed after actual stop") {
                var resumed = false
                instrumentation.runOnMainSync {
                    resumed = !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        ViewModelProvider(activity)[LiveScanViewModel::class.java] === live
                }
                resumed && device.currentPackageName == context.packageName
            }
            check(device.wait(Until.hasObject(text(R.string.live_video_tracker_released)), 15_000))
            check(retryButton(true).isEnabled)
            check(live.waitingForVideo.value && !live.recoveringOwner.value && live.captureModelEpoch() == null)
            check(engine.modelEpoch() == active)
            retryButton(true).click()
            await("explicit recovery acquires new Live owner") { live.captureModelEpoch() != null }
            val newEpoch = requireNotNull(live.captureModelEpoch())
            check(newEpoch != active && engine.modelEpoch() == newEpoch)
            check(engine.detectorEpoch() == detector && engine.activeVideoTrackerEpoch.value == null)
            check(!live.waitingForVideo.value)
            check(engine.runForModelEpoch(active) { false } == null)
            check(runBlocking { withTimeout(5_000) { app.repository.allSessions.first() } } == sessionsBefore)
            Log.i("ShelfPulseLeaseQA", "lifecycle=$language actual_stop_release_resume_explicit_retry_verified")
        } finally {
            lease?.let(engine::releaseVideoTracker)
            instrumentation.runOnMainSync {
                target?.finishAndRemoveTask()
            }
            bitmap.recycle()
        }
    }
}
