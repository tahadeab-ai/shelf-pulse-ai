package com.shelfpulse.ai

import android.app.LocaleManager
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
import androidx.core.view.WindowCompat
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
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
 * Marker commands use the real Activity ViewModel; physical touchscreen/handset is not asserted. */
@RunWith(AndroidJUnit4::class)
class ManualGalleryFixtureTest {
    @Test fun captureManualGallery(): Unit = runBlocking(Dispatchers.IO) {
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
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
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
            val desiredTheme = if (language == "en") ShelfPulseThemeMode.LIGHT else ShelfPulseThemeMode.DARK
            val storage = ShelfPulseThemeStorage(app)
            check(storage.read() == ShelfPulseThemeMode.DARK)
            fun selectedThemeReady(): Boolean {
                var barsMatch = false
                instrumentation.runOnMainSync {
                    val bars = WindowCompat.getInsetsController(host.window, host.window.decorView)
                    barsMatch = bars.isAppearanceLightStatusBars == (desiredTheme == ShelfPulseThemeMode.LIGHT) &&
                        bars.isAppearanceLightNavigationBars == (desiredTheme == ShelfPulseThemeMode.LIGHT)
                }
                return storage.read() == desiredTheme && barsMatch
            }
            if (language == "en") {
                clickLabel(host.getString(R.string.tab_history))
                await("History appearance entry") { uiNode(host.getString(R.string.history_title), false) != null }
                repeat(8) {
                    if (uiNode(host.getString(R.string.appearance_title), true) == null) {
                        val x = device.displayWidth / 2
                        device.swipe(x, device.displayHeight * 66 / 100, x, device.displayHeight * 38 / 100, 18)
                        delay(200)
                    }
                }
                clickLabel(host.getString(R.string.appearance_title))
                clickLabel(host.getString(R.string.appearance_light))
                await("actual persisted appearance and matching shell bars") { selectedThemeReady() }
                clickLabel(host.getString(R.string.btn_close))
                await("actual appearance dialog dismissed") { uiNode(host.getString(R.string.appearance_system), false) == null }
                check(selectedThemeReady())
                clickLabel(host.getString(R.string.tab_snap_verify))
                await("actual English light manual title") { uiNode(host.getString(R.string.manual_photo_title), false) != null }
            }
            fun foreground(): Boolean = inspectResumedHost(language) === host
            val gallery = File(app.filesDir, "manual-gallery")
            check(gallery.mkdir() || gallery.isDirectory)
            val theme = if (language == "en") "light" else "dark"
            val expectedNight = if (theme == "dark") android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            check((host.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == expectedNight)
            await("actual selected shell appearance") { selectedThemeReady() }
            suspend fun capture(stage: String) {
                await("foreground screenshot $stage") { foreground() && offline() }
                instrumentation.waitForIdleSync()
                device.waitForIdle()
                delay(350)
                check(foreground() && offline() && selectedThemeReady())
                val target = File(gallery, "$language-$theme-$stage.png")
                check(!target.exists())
                val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    check(screenshot.width == 480 && screenshot.height == 960)
                    java.io.FileOutputStream(target).use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { screenshot.recycle() }
                check(target.isFile && target.length() in 1..2_000_000)
                Log.i("ShelfPulseManualQA", "MANUAL_GALLERY_CAPTURE $language-$theme-$stage")
            }
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_photo_title)).pkg(app.packageName)), 30_000))
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_camera_optional)).pkg(app.packageName)), 30_000))
            check(uiNode(host.getString(R.string.manual_enable_camera), true) != null)
            check(device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            check(device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            capture("import")
            // The system Photo Picker is available as a text button, not a camera control.
            clickLabel(host.getString(R.string.btn_import_photo))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_PICKER_REACHED " + language)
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
            // Barcode form remains usable but does not offer an enabled camera scanner.
            clickLabel(host.getString(R.string.btn_link_barcode_sku))
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.sheet_barcode_title)).pkg(app.packageName)), 30_000))
            check(device.wait(Until.hasObject(By.clazz("android.widget.EditText").pkg(app.packageName)), 30_000))
            // Disabled Compose controls may be omitted from the accessibility tree; assert no enabled scanner instead.
            check(uiNode(host.getString(R.string.btn_toggle_camera), true) == null)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            device.pressBack()
            await("manual confirm dialog after SKU dismissal") { uiNode(host.getString(R.string.manual_confirm_title), false) != null }
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_cancel)).pkg(app.packageName)), 30_000)).click()
            check(emptyInventory() && vm.uiState.value.visibleCount == 0)
            instrumentation.runOnMainSync {
                val stale = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                try { check(!vm.processImportedBitmap(stale, state.generation - 1)) } finally { stale.recycle() }
                check(vm.uiState.value.capturedBitmap === state.capturedBitmap)
                vm.setScanMode(ScanMode.SAHI_2X2)
                check(vm.uiState.value.scanMode == ScanMode.SINGLE_640)
                vm.addManualMarker(0.25f, 0.5f)
                vm.addManualMarker(0.65f, 0.5f)
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 1)
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 2)
            }
            check(vm.uiState.value.detections.all { it.isManualMarker && it.score == 0f })
            val label = requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.manual_products_marked)).pkg(app.packageName)), 30_000))
            check(label.parent?.findObject(By.text(Pattern.compile("[0-9]+"))) != null)
            check(label.parent?.findObject(By.text("2")) != null)
            check(emptyInventory())
            capture("review")
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_PICKER_AND_MARKERS " + language)
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            capture("confirm")
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save)).pkg(app.packageName)), 30_000)).click()
            await("explicit save and photo settled") {
                vm.savingDrafts.value.isEmpty() && portable.countRestoreSessions() == 1L && portable.countRestoreRecords() == 2L
            }
            val dao = app.database.inventoryDao()
            val row = dao.getAllSessions().first().single()
            val id = row.id
            val session = requireNotNull(app.repository.getSessionById(id))
            val records = app.repository.getRecordsForSession(id)
            check(session.mode == MANUAL_SNAP_MODE && session.totalCount == 2 && session.rawBoxCount == 0 &&
                session.mergedBoxCount == 0 && session.tileCount == 0 && session.syncStatus == "LOCAL_ONLY" &&
                session.syncConnectionId == null && records.size == 2 && records.all { it.isManual && it.confidence == 0f })
            check(requireNotNull(session.photoPath).let { File(it).isFile })
            check(app.repository.getPendingSyncSessions().isEmpty())
            val json = JSONObject(ExportManager.generateJsonString(session, records))
            check(json.getJSONObject("session").getString("mode") == MANUAL_SNAP_MODE)
            check(json.getJSONObject("metrics").getInt("autoCount") == 0 && json.getJSONObject("metrics").isNull("avgConfidence"))
            check(ExportManager.generateCsvString(session, records).contains(MANUAL_SNAP_MODE))
            check(ExportManager.generateAllSessionsCsvString(listOf(session)).contains(MANUAL_SNAP_MODE))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_DB_EXPORT " + language)
            // Proven gallery selector: Compose navigation may expose text rather than content-description.
            fun nodes(id: Int): List<UiObject2> = device.findObjects(By.text(host.getString(id)).pkg(app.packageName)) +
                device.findObjects(By.desc(host.getString(id)).pkg(app.packageName))
            fun visible(id: Int) = nodes(id).any { !it.visibleBounds.isEmpty }
            fun clickNavigation(id: Int): Boolean {
                for (node in nodes(id).filter { !it.visibleBounds.isEmpty && it.isEnabled }) {
                    var target: UiObject2? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) {
                        target.click()
                        return true
                    }
                }
                return false
            }
            await("actual History navigation selector") { clickNavigation(R.string.tab_history) }
            await("actual History route") { visible(R.string.history_title) }
            repeat(8) {
                if (!visible(R.string.manual_history_label)) {
                    val x = device.displayWidth / 2
                    device.swipe(x, device.displayHeight * 66 / 100, x, device.displayHeight * 38 / 100, 18)
                    delay(200)
                }
            }
            check(visible(R.string.manual_history_label))
            capture("history")
            clickLabel(host.getString(R.string.btn_export_share))
            await("actual export format sheet") { uiNode(host.getString(R.string.sheet_export_title), false) != null }
            capture("export")
            device.pressBack()
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_EXPLICIT_LOCAL_SAVE_HISTORY_EXPORT " + language)
            check(!app.nativeEngine.modelReady.value && offline())
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_MANUAL_SAVE_VERIFIED " + language)
        } finally {
            // The CI matrix creates a fresh disposable emulator per language and destroys it.
            // Android may conceal the row owner after Photo Picker access; never delete an
            // unverifiable media row. This fixture contains only the generated synthetic image.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
