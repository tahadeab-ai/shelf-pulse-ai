package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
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
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern

/** Disposable actual no-camera emulator; real CameraX provider/bind failure and Photo Picker.
 * No model, physical device, or injected camera outcome. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ManualCameraUnavailableFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun manualPickerAfterGenuineCameraUnavailable(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "ar" || language == "en")
        val device = UiDevice.getInstance(instrumentation)
        val portable = app.database.portableInventoryDao()
        suspend fun emptyInventory(): Boolean = portable.countRestoreSessions() == 0L &&
            portable.countRestoreRecords() == 0L && portable.countRestoreCatalog() == 0L &&
            portable.countRestoreUncertainties() == 0L
        check(emptyInventory())
        check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null)
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val cameraManager = requireNotNull(app.getSystemService(CameraManager::class.java))
        check(cameraManager.cameraIdList.isEmpty()) { "Camera-less fixture did not expose an empty camera inventory" }
        Log.i("ShelfPulseNoCameraQA", "NO_CAMERA_INVENTORY_GRANTED $language")
        check(!SyncPreferences(app).readState().config.enabled)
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
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(40f, 50f, 130f, 200f, Paint().apply { color = Color.BLUE })
            drawRect(170f, 50f, 260f, 200f, Paint().apply { color = Color.RED })
        }
        val png = ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        bitmap.recycle()
        val resolver = app.contentResolver
        val name = "shelfpulse-no-camera-fixture-${language}.png"
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse manual QA")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }))
        var activity: MainActivity? = null
        fun assertOwnedRow() {
            requireNotNull(resolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == app.packageName && it.getString(1) == name && !it.moveToNext())
            }
        }
        try {
            assertOwnedRow()
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(png) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            assertOwnedRow()
            // Start in actual English. Switch only via the same real History language control
            // verified in ordinary-launch run 51989877585; never mutate application locale in test code.
            check(localeManager.applicationLocales.get(0)?.language == "en")
            instrumentation.waitForIdleSync()
            val launched = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            var readyHost: MainActivity? = null
            var lastStatus = "no check"
            fun inspectResumedHost(wantedLanguage: String): MainActivity? {
                var actual: MainActivity? = null
                var lifecycle = "none"
                var locale = "none"
                var rtl = false
                var destroyed = false
                var resumedCount = 0
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                    resumedCount = resumed.size
                    val candidate = resumed.singleOrNull()
                    if (candidate != null) {
                        lifecycle = candidate.lifecycle.currentState.name
                        locale = candidate.resources.configuration.locales.get(0)?.language ?: "none"
                        rtl = candidate.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
                        destroyed = candidate.isDestroyed
                        if (!destroyed && lifecycle == "RESUMED" && locale == wantedLanguage && rtl == (wantedLanguage == "ar")) actual = candidate
                    }
                }
                val packageMatches = device.currentPackageName == app.packageName
                val offlineNow = offline()
                lastStatus = "resumedCount=$resumedCount lifecycle=$lifecycle locale=$locale rtl=$rtl destroyed=$destroyed packageMatches=$packageMatches offline=$offlineNow"
                return actual.takeIf { packageMatches && offlineNow }
            }
            fun uiNode(label: String, requireClickable: Boolean): UiObject2? {
                val nodes = device.findObjects(By.text(label).pkg(app.packageName)) +
                    device.findObjects(By.desc(label).pkg(app.packageName))
                for (node in nodes.filter { it.isEnabled && !it.visibleBounds.isEmpty }) {
                    var target: UiObject2? = node
                    if (requireClickable) while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) return target
                }
                return null
            }
            suspend fun clickLabel(label: String) {
                await("actual click $label") {
                    val target = uiNode(label, true)
                    if (target == null) false else { target.click(); true }
                }
            }
            val englishHost = try {
                await("actual manual English Activity foreground") {
                    readyHost = inspectResumedHost("en"); readyHost != null
                }
                requireNotNull(readyHost)
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseNoCameraDiag", "EN_FOREGROUND_FAILURE " + lastStatus)
                throw failure
            }
            await("actual English camera unavailable") { uiNode(englishHost.getString(R.string.snap_camera_unavailable_import), false) != null }
            Log.i("ShelfPulseNoCameraDiag", "EN_FOREGROUND_READY $lastStatus")
            val host = if (language == "ar") {
            clickLabel(englishHost.getString(R.string.tab_history))
            await("actual English History") { uiNode(englishHost.getString(R.string.history_title), false) != null }
            val enTitleX = requireNotNull(uiNode(englishHost.getString(R.string.history_title), false)).visibleBounds.centerX()
            val enLangX = requireNotNull(uiNode("English", true)).visibleBounds.centerX()
            check(enTitleX < enLangX)
            clickLabel("English")
            try {
                await("Arabic History after actual UI switch") {
                    readyHost = inspectResumedHost("ar")
                    readyHost != null && uiNode("سجلات الجرد", false) != null &&
                        uiNode("العربية", true) != null
                }
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseNoCameraDiag", "AR_FOREGROUND_FAILURE " + lastStatus +
                    " systemMatchesArabic=${localeManager.applicationLocales.get(0)?.language == "ar"} arabicHistory=${uiNode("سجلات الجرد", false) != null}")
                throw failure
            }
            val arabicHost = requireNotNull(readyHost)
            activity = arabicHost
            check(arabicHost !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
            val arTitleX = requireNotNull(uiNode("سجلات الجرد", false)).visibleBounds.centerX()
            val arLangX = requireNotNull(uiNode("العربية", true)).visibleBounds.centerX()
            check(arTitleX > arLangX)
            clickLabel(arabicHost.getString(R.string.tab_snap_verify))
            await("actual Arabic camera unavailable") { uiNode(arabicHost.getString(R.string.snap_camera_unavailable_import), false) != null }
            Log.i("ShelfPulseNoCameraDiag", "AR_LOCALIZED_RESUMED " + lastStatus)
            arabicHost
            } else englishHost

            activity = host
            fun foreground(): Boolean = inspectResumedHost(language) === host
            fun labelled(label: String): List<UiObject2> =
                device.findObjects(By.text(label).pkg(app.packageName)) +
                    device.findObjects(By.desc(label).pkg(app.packageName))
            fun clickable(label: String): UiObject2? = uiNode(label, true)
            Log.i("ShelfPulseNoCameraDiag", "LOCALE_HOST_READY $language $lastStatus")
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            val unavailable = host.getString(R.string.snap_camera_unavailable_import)
            val shutter = host.getString(R.string.btn_capture)
            val importLabel = host.getString(R.string.btn_import_photo)
            await("actual CameraX unavailable UI") {
                foreground() && labelled(unavailable).any { !it.visibleBounds.isEmpty }
            }
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            check(cameraManager.cameraIdList.isEmpty())
            check(labelled(host.getString(R.string.manual_camera_optional)).isEmpty()) // not the denied-permission branch
            // Accessibility descendants may expose icon contentDescription but omit the disabled
            // button itself. Diagnose that projection, then verify actual Compose semantics.
            val labelledShutter = labelled(shutter)
            val visibleShutter = labelledShutter.filter { !it.visibleBounds.isEmpty }
            val ancestorFacts = visibleShutter.take(4).map { node ->
                generateSequence(node) { it.parent }.take(5).joinToString("/") {
                    "enabled=${it.isEnabled},clickable=${it.isClickable},visible=${!it.visibleBounds.isEmpty}"
                }
            }.joinToString(";")
            Log.i("ShelfPulseNoCameraDiag", "SHUTTER_A11Y $language labelled=${labelledShutter.size} visible=${visibleShutter.size} chains=$ancestorFacts")
            val labelledMatcher = hasContentDescription(shutter)
            val disabled = isNotEnabled()
            val merged = compose.onAllNodes(labelledMatcher and disabled).fetchSemanticsNodes()
            val directUnmerged = compose.onAllNodes(labelledMatcher and disabled, useUnmergedTree = true).fetchSemanticsNodes()
            val parentUnmerged = compose.onAllNodes(hasAnyDescendant(labelledMatcher) and disabled, useUnmergedTree = true).fetchSemanticsNodes()
            Log.i("ShelfPulseNoCameraDiag", "SHUTTER_COMPOSE $language merged=${merged.size} directUnmerged=${directUnmerged.size} parentUnmerged=${parentUnmerged.size}")
            val control = when {
                merged.size == 1 -> compose.onNode(labelledMatcher and disabled)
                merged.isEmpty() && directUnmerged.size == 1 ->
                    compose.onNode(labelledMatcher and disabled, useUnmergedTree = true)
                merged.isEmpty() && directUnmerged.isEmpty() && parentUnmerged.size == 1 ->
                    compose.onNode(hasAnyDescendant(labelledMatcher) and disabled, useUnmergedTree = true)
                else -> error("No unique disabled shutter semantics")
            }
            control.assertIsDisplayed().assertIsNotEnabled()
            val bounds = control.fetchSemanticsNode().boundsInRoot
            check(bounds.width > 0f && bounds.height > 0f)
            Log.i("ShelfPulseNoCameraDiag", "SHUTTER_DISABLED_BOUNDS $language width=${bounds.width.toInt()} height=${bounds.height.toInt()}")
            // Touch hit-testing on the actual disabled control, not a semantics click.
            control.performTouchInput { click() }
            delay(600)
            check(foreground() && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE &&
                vm.uiState.value.capturedBitmap == null && !app.nativeEngine.modelReady.value &&
                app.nativeEngine.detectorEpoch() == null && emptyInventory())
            check(labelled(unavailable).any { !it.visibleBounds.isEmpty } && clickable(importLabel) != null)
            Log.i("ShelfPulseNoCameraQA", "NO_CAMERA_UNAVAILABLE_SHUTTER_DISABLED $language")
            requireNotNull(clickable(importLabel)).click()
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000))
            val images = device.findObjects(thumbnail)
            check(images.size == 1)
            images.single().click()
            await("actual picker manual review") { foreground() && vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW }
            val state = vm.uiState.value
            check(state.capturedBitmap?.width == 320 && state.capturedBitmap?.height == 240)
            check(state.isManualReview && state.visibleCount == 0 && state.telemetry.tileCount == 0 &&
                state.telemetry.rawBoxCount == 0 && state.telemetry.mergedBoxCount == 0 && state.telemetry.totalLatencyMs == 0f)
            check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null && emptyInventory())
            check(offline() && app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseNoCameraQA", "NO_CAMERA_PICKER_MANUAL_REVIEW_NO_MODEL_DB0 $language")
        } catch (failure: Throwable) {
            Log.i("ShelfPulseNoCameraDiag", "FIXTURE_FAILURE $language type=${failure.javaClass.simpleName} offline=${offline()} granted=${app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED} cameraCount=${runCatching { cameraManager.cameraIdList.size }.getOrDefault(-1)}")
            throw failure
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
            // The outer workflow destroys the isolated emulator. Never delete an unverified media row.
        }
    }
}
