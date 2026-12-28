package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable emulator, actual virtual rear camera, one physical shutter touch.
 * No media import, fabricated photo, detector, or inventory save. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ManualSnapActualCaptureFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun oneActualVirtualCameraCaptureEntersManualReview(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        check(InstrumentationRegistry.getArguments().getString("fixtureLocale") == "en")
        val device = UiDevice.getInstance(instrumentation)
        val portable = app.database.portableInventoryDao()
        suspend fun emptyInventory(): Boolean =
            portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
                portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L
        fun modelIdle(): Boolean = !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null
        check(emptyInventory() && modelIdle() && !SyncPreferences(app).readState().config.enabled)
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        suspend fun await(label: String, predicate: suspend () -> Boolean) {
            try { withTimeout(45_000) { while (!predicate()) delay(50) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(label, e) }
        }
        await("fixture offline") { offline() }
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val cameraManager = requireNotNull(app.getSystemService(CameraManager::class.java))
        val facings = cameraManager.cameraIdList.map { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
        }
        check(facings.any { it == CameraCharacteristics.LENS_FACING_BACK })
        check(facings.none { it == CameraCharacteristics.LENS_FACING_FRONT })
        Log.i("ShelfPulseCaptureQA", "SNAP_CAPTURE_BACK_CAMERA_GRANTED en")
        Log.i("ShelfPulseCaptureDiag", "CAMERA_INVENTORY total=${facings.size} back=${facings.count { it == CameraCharacteristics.LENS_FACING_BACK }} front=${facings.count { it == CameraCharacteristics.LENS_FACING_FRONT }}")
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        check(localeManager.applicationLocales.get(0)?.language == "en")
        var activity: MainActivity? = null
        var lastHost = "not launched"
        try {
            instrumentation.waitForIdleSync()
            activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            var readyHost: MainActivity? = null
            fun inspectResumedHost(): MainActivity? {
                var actual: MainActivity? = null
                var resumedCount = 0
                var locale = "none"
                var rtl = false
                var lifecycle = "none"
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                    resumedCount = resumed.size
                    val candidate = resumed.singleOrNull()
                    if (candidate != null) {
                        locale = candidate.resources.configuration.locales.get(0)?.language ?: "none"
                        rtl = candidate.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
                        lifecycle = candidate.lifecycle.currentState.name
                        if (!candidate.isDestroyed && locale == "en" && !rtl && candidate.lifecycle.currentState == Lifecycle.State.RESUMED)
                            actual = candidate
                    }
                }
                val pkgMatches = device.currentPackageName == app.packageName
                val off = offline()
                lastHost = "resumed=$resumedCount locale=$locale rtl=$rtl lifecycle=$lifecycle packageMatches=$pkgMatches offline=$off"
                return actual.takeIf { pkgMatches && off }
            }
            await("actual English foreground") { readyHost = inspectResumedHost(); readyHost != null }
            val host = requireNotNull(readyHost)
            activity = host
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            val initial = vm.uiState.value
            check(vm.manualOnly && initial.scanStatus == PhotoScanStatus.IDLE && initial.capturedBitmap == null)
            val shutter = host.getString(R.string.btn_capture)
            val shutterMatcher = hasContentDescription(shutter) and hasClickAction() and isEnabled()
            compose.waitForIdle()
            var readyCount = -1
            try {
                compose.waitUntil(timeoutMillis = 45_000L) {
                    readyCount = runCatching { compose.onAllNodes(shutterMatcher).fetchSemanticsNodes().size }.getOrDefault(-1)
                    readyCount == 1
                }
            } catch (failure: Throwable) {
                Log.i("ShelfPulseCaptureDiag", "SHUTTER_TIMEOUT count=$readyCount $lastHost")
                throw failure
            }
            val control = compose.onNode(shutterMatcher).assertIsDisplayed().assertIsEnabled()
            val bounds = control.fetchSemanticsNode().boundsInRoot
            check(bounds.width > 0f && bounds.height > 0f)
            val cameraError = hasText(host.getString(R.string.snap_camera_unavailable_import), substring = false, ignoreCase = false)
            val photoError = hasText(host.getString(R.string.snap_capture_failed_import), substring = false, ignoreCase = false)
            check(compose.onAllNodes(cameraError or photoError).fetchSemanticsNodes().isEmpty())
            check(inspectResumedHost() === host && emptyInventory() && modelIdle())
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseCaptureDiag", "SHUTTER_READY width=${bounds.width.toInt()} height=${bounds.height.toInt()} $lastHost")
            // Exactly one physical touch; never use semantic performClick or gallery.
            control.performTouchInput { click() }
            Log.i("ShelfPulseCaptureQA", "SNAP_CAPTURE_SHUTTER_TOUCH_ONCE en")
            await("actual camera photo manual review") {
                inspectResumedHost() === host && vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW
            }
            compose.waitForIdle()
            val result = vm.uiState.value
            val photo = requireNotNull(result.capturedBitmap)
            check(!photo.isRecycled && photo.width > 0 && photo.height > 0 && photo.allocationByteCount > 0)
            check(result.generation == initial.generation + 1 && result.isManualReview && result.visibleCount == 0 &&
                result.detections.isEmpty() && result.telemetry.tileCount == 0 &&
                result.telemetry.rawBoxCount == 0 && result.telemetry.mergedBoxCount == 0 &&
                result.telemetry.totalLatencyMs == 0f && !result.isSaved)
            val instructions = hasText(host.getString(R.string.manual_photo_instructions), substring = false, ignoreCase = false)
            compose.onNode(instructions).assertIsDisplayed()
            delay(600)
            val stable = vm.uiState.value
            check(stable.generation == result.generation && stable.capturedBitmap === photo && !photo.isRecycled &&
                stable.scanStatus == PhotoScanStatus.MANUAL_REVIEW)
            check(emptyInventory() && modelIdle() && inspectResumedHost() === host)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseCaptureDiag", "PHOTO_ACCEPTED width=${photo.width} height=${photo.height} generationAdvancedOnce=true modelIdle=true dbEmpty=true")
            Log.i("ShelfPulseCaptureQA", "SNAP_CAPTURE_ACTUAL_MANUAL_REVIEW_NO_MODEL_DB0 en")
        } catch (failure: Throwable) {
            Log.i("ShelfPulseCaptureDiag", "CAPTURE_FAILURE type=${failure.javaClass.simpleName} offline=${offline()} modelIdle=${modelIdle()} $lastHost")
            throw failure
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
