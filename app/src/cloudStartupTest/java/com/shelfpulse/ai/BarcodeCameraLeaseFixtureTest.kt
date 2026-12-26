package com.shelfpulse.ai

import android.app.LocaleManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Observer
import androidx.camera.core.CameraInfo
import java.util.concurrent.TimeUnit
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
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
import com.shelfpulse.ai.data.backup.PortableInventoryImport
import com.shelfpulse.ai.data.backup.RoomPortableInventoryExport
import com.shelfpulse.ai.data.backup.RoomPortableInventoryRestore
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.regex.Pattern

/** Disposable actual emulator: denied CAMERA, real picker, manual Activity state, explicit UI save.
 * Uses a disposable emulator camera only; no optical barcode detection or physical handset claim. */
@RunWith(AndroidJUnit4::class)
class BarcodeCameraLeaseFixtureTest {
    @Test fun barcodeCameraLeaseActual(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en")
        val scenario = requireNotNull(InstrumentationRegistry.getArguments().getString("cameraScenario"))
        check(scenario == "denied" || scenario == "granted")
        val granted = scenario == "granted"
        val device = UiDevice.getInstance(instrumentation)
        val portable = app.database.portableInventoryDao()
        suspend fun emptyInventory(): Boolean = portable.countRestoreSessions() == 0L &&
            portable.countRestoreRecords() == 0L && portable.countRestoreCatalog() == 0L &&
            portable.countRestoreUncertainties() == 0L
        check(emptyInventory())
        check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null)
        check((app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) == granted)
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
        val name = "shelfpulse-manual-fixture-${language}.png"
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
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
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
                lastStatus = "lifecycle=$lifecycle locale=$locale rtl=$rtl destroyed=$destroyed packageMatches=$packageMatches offline=$offlineNow"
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
                Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_EN_FOREGROUND_DIAGNOSTIC " + lastStatus)
                throw failure
            }
            await("actual English manual title") { uiNode("Manual photo review • No AI", false) != null }
            val host = if (language == "ar") {
            clickLabel("History")
            await("actual English History") { uiNode("Inventory Records", false) != null }
            val enTitleX = requireNotNull(uiNode("Inventory Records", false)).visibleBounds.centerX()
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
                Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_AR_FOREGROUND_DIAGNOSTIC " + lastStatus +
                    " system=${localeManager.applicationLocales.toLanguageTags()} arabicHistory=${uiNode("سجلات الجرد", false) != null}")
                throw failure
            }
            val arabicHost = requireNotNull(readyHost)
            activity = arabicHost
            check(arabicHost !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
            val arTitleX = requireNotNull(uiNode("سجلات الجرد", false)).visibleBounds.centerX()
            val arLangX = requireNotNull(uiNode("العربية", true)).visibleBounds.centerX()
            check(arTitleX > arLangX)
            clickLabel("التقاط وتحقق")
            await("actual Arabic manual title") { uiNode("مراجعة الصورة يدوياً • بدون ذكاء اصطناعي", false) != null }
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_AR_LOCALIZED_RESUMED " + lastStatus)
            arabicHost
            } else englishHost
            activity = host
            fun foreground(): Boolean = inspectResumedHost(language) === host
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_photo_title)).pkg(app.packageName)), 30_000))
            check((app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) == granted)
            if (!granted) {
                check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_camera_optional)).pkg(app.packageName)), 30_000))
                check(uiNode(host.getString(R.string.manual_enable_camera), true) != null)
                check(device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
                check(device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            }
            clickLabel(host.getString(R.string.btn_import_photo))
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
            // Zero manual markers are never an automatic result; require explicit dialog confirmation.
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            // Barcode form is reachable with or without CAMERA. A granted emulator
            // exercises actual CameraX state transitions, not optical decoding.
            clickLabel(host.getString(R.string.btn_link_barcode_sku))
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.sheet_barcode_title)).pkg(app.packageName)), 30_000))
            check(device.wait(Until.hasObject(By.clazz("android.widget.EditText").pkg(app.packageName)), 30_000))
            val toggle = host.getString(R.string.btn_toggle_camera)
            if (!granted) {
                check(uiNode(toggle, true) == null)
                check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                device.pressBack()
                Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_DENIED_FORM_VERIFIED")
            } else {
                val provider = ProcessCameraProvider.getInstance(app).get(20, TimeUnit.SECONDS)
                lateinit var camera: CameraInfo
                val observer = Observer<CameraState> {}
                instrumentation.runOnMainSync {
                    camera = CameraSelector.DEFAULT_BACK_CAMERA.filter(provider.availableCameraInfos).first()
                    camera.cameraState.observeForever(observer)
                }
                try {
                    fun cameraState(): CameraState.Type? {
                        var type: CameraState.Type? = null
                        instrumentation.runOnMainSync { type = camera.cameraState.value?.type }
                        return type
                    }
                    await("parent capture released camera") { cameraState() == CameraState.Type.CLOSED }
                    val before = device.findObjects(By.clazz("android.widget.EditText").pkg(app.packageName))
                        .filter { !it.visibleBounds.isEmpty }.minByOrNull { it.visibleBounds.top }?.text
                    fun toggleDiagnostics(stage: String) {
                        val actualGranted = app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_TOGGLE_DIAGNOSTIC stage=$stage permission=$actualGranted state=${cameraState()} width=${device.displayWidth}")
                        val matches = device.findObjects(By.descContains(toggle)) + device.findObjects(By.text(toggle))
                        for (node in matches.take(8)) {
                            Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_TOGGLE_NODE text=${node.text} desc=${node.contentDescription} enabled=${node.isEnabled} clickable=${node.isClickable} bounds=${node.visibleBounds} pkg=${node.applicationPackage}")
                        }
                        val labels = listOf(host.getString(R.string.sheet_barcode_title), host.getString(R.string.sheet_barcode_subtitle))
                        for (label in labels) {
                            for (node in device.findObjects(By.text(label).pkg(app.packageName)).take(3)) {
                                Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_HEADER_NODE label=$label bounds=${node.visibleBounds} enabled=${node.isEnabled}")
                            }
                        }
                        for (node in device.findObjects(By.pkg(app.packageName).clickable(true)).take(24)) {
                            Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_CLICKABLE_NODE text=${node.text} desc=${node.contentDescription} enabled=${node.isEnabled} bounds=${node.visibleBounds}")
                        }
                    }
                    // The first fixture failed before clicking. Wait for the real
                    // modal sheet to settle, then inspect its exact visible tree.
                    device.waitForIdle()
                    toggleDiagnostics("initial")
                    if (uiNode(toggle, true) == null) {
                        val x = device.displayWidth / 2
                        device.swipe(x, device.displayHeight * 43 / 100, x, device.displayHeight * 72 / 100, 20)
                        device.waitForIdle()
                        toggleDiagnostics("after-scroll-top")
                    }
                    try {
                        await("visible enabled barcode scanner toggle") { uiNode(toggle, true) != null }
                    } catch (failure: AssertionError) {
                        toggleDiagnostics("missing-toggle")
                        throw failure
                    }
                    clickLabel(toggle)
                    await("first barcode mini scanner opens") { cameraState() == CameraState.Type.OPEN }
                    clickLabel(toggle)
                    await("toggle off retires scanner camera") { cameraState() == CameraState.Type.CLOSED }
                    val after = device.findObjects(By.clazz("android.widget.EditText").pkg(app.packageName))
                        .filter { !it.visibleBounds.isEmpty }.minByOrNull { it.visibleBounds.top }?.text
                    check(before == after && emptyInventory())
                    Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_ACTUAL_TOGGLE_RELEASE")
                    // Re-enter, then dismiss with a live binding. This exercises separate generations.
                    clickLabel(toggle)
                    await("second barcode mini scanner opens") { cameraState() == CameraState.Type.OPEN }
                    device.pressBack()
                    await("sheet dismissal retires scanner camera") { cameraState() == CameraState.Type.CLOSED }
                    await("manual confirm dialog after scanner dismissal") { uiNode(host.getString(R.string.manual_confirm_title), false) != null }
                    // Rapid open/dismiss while the provider callback may still be queued.
                    clickLabel(host.getString(R.string.btn_link_barcode_sku))
                    await("reopened barcode sheet") { uiNode(toggle, true) != null }
                    clickLabel(toggle)
                    device.pressBack()
                    await("rapid dismiss returns manual confirm") { uiNode(host.getString(R.string.manual_confirm_title), false) != null }
                    delay(1500)
                    check(cameraState() == CameraState.Type.CLOSED && emptyInventory())
                    Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_ACTUAL_DISMISS_RELEASE")
                } finally {
                    instrumentation.runOnMainSync { camera.cameraState.removeObserver(observer) }
                }
            }
            await("manual confirm dialog after SKU dismissal") { uiNode(host.getString(R.string.manual_confirm_title), false) != null }
            clickLabel(host.getString(R.string.btn_cancel))
            check(emptyInventory() && vm.uiState.value.visibleCount == 0 && !app.nativeEngine.modelReady.value)
            check(offline() && (app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) == granted)
            Log.i("ShelfPulseManualQA", "SHELFPULSE_BARCODE_LEASE_ACTUAL_VERIFIED " + scenario)
        } finally {
            // The CI matrix creates a fresh disposable emulator per language and destroys it.
            // Android may conceal the row owner after Photo Picker access; never delete an
            // unverifiable media row. This fixture contains only the generated synthetic image.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
