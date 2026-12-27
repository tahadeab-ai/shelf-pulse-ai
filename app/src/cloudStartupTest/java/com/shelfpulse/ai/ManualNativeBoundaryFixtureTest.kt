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
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.regex.Pattern

/** Disposable x86_64 debug emulator with extracted JNI packaging.
 * Real bilingual manual UI, photo picker, screen taps and explicit local save.
 * The instrumentation reads only its own process maps; no paths/addresses/screenshots retained. */
@RunWith(AndroidJUnit4::class)
class ManualNativeBoundaryFixtureTest {
    @Test fun verifyManualNativeBoundary(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en") // Arabic full runtime verified separately on unchanged product source.
        val device = UiDevice.getInstance(instrumentation)
        // JNI must be physically extracted for this exact fixture: otherwise an
        // uncompressed .so may be mapped via base.apk offsets without its name.
        // The source/debug behavior is exercised, not release packaging.
        val library = File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so")
        check(library.isFile && library.length() > 0L) { "Expected extracted shelf native library" }
        check(android.app.Application.getProcessName() == app.packageName)
        check(android.os.Process.myUid() == app.applicationInfo.uid)
        fun assertNativeUnmapped(stage: String) {
            var mappings = 0
            var artMapped = false
            var shelfMapped = false
            File("/proc/self/maps").bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    mappings++
                    if ("libart.so" in line || "libartd.so" in line) artMapped = true
                    if ("lib_shelfpulse_native.so" in line) shelfMapped = true
                }
            }
            check(mappings > 10 && artMapped) { "Own process maps unreadable or incomplete at $stage" }
            check(!shelfMapped) { "Forbidden shelf JNI library mapped at $stage" }
            check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.nativeEngine.modelEpoch() == null)
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_NATIVE_UNMAPPED $language $stage")
        }
        assertNativeUnmapped("BOOTSTRAP")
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
        // Poll observations only. A stale accessibility object means this
        // entire sample is unknown, never that a node was absent. Reacquire
        // fresh nodes on the next bounded sample; propagate every other error.
        suspend fun await(label: String, stableSamples: Int = 1, predicate: suspend () -> Boolean) {
            require(stableSamples >= 1)
            try {
                withTimeout(45_000) {
                    var consecutive = 0
                    while (consecutive < stableSamples) {
                        val matches = try { predicate() } catch (_: StaleObjectException) { false }
                        consecutive = if (matches) consecutive + 1 else 0
                        if (consecutive < stableSamples) delay(50)
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(label, e) }
        }
        suspend fun <T> readFresh(label: String, read: () -> T): T {
            var observed: (() -> T)? = null
            await(label) {
                val value = read()
                observed = { value }
                true
            }
            return requireNotNull(observed).invoke()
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
                var target: UiObject2? = null
                await("actual click target $label") {
                    target = uiNode(label, true)
                    target != null
                }
                // Dispatch at most once. A failure from click itself is not
                // an observation error and must never trigger an automatic retry.
                requireNotNull(target).click()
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
            val enTitleX = readFresh("English History title bounds") { requireNotNull(uiNode("Inventory Records", false)).visibleBounds.centerX() }
            val enLangX = readFresh("English language control bounds") { requireNotNull(uiNode("English", true)).visibleBounds.centerX() }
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
                    " system=${localeManager.applicationLocales.toLanguageTags()} arabicHistory=${readFresh("Arabic history diagnostic") { uiNode("سجلات الجرد", false) != null }}")
                throw failure
            }
            val arabicHost = requireNotNull(readyHost)
            activity = arabicHost
            check(arabicHost !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
            val arTitleX = readFresh("Arabic History title bounds") { requireNotNull(uiNode("سجلات الجرد", false)).visibleBounds.centerX() }
            val arLangX = readFresh("Arabic language control bounds") { requireNotNull(uiNode("العربية", true)).visibleBounds.centerX() }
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
                    if (readFresh("appearance entry visibility") { uiNode(host.getString(R.string.appearance_title), true) == null }) {
                        val x = device.displayWidth / 2
                        device.swipe(x, device.displayHeight * 66 / 100, x, device.displayHeight * 38 / 100, 18)
                        delay(200)
                    }
                }
                clickLabel(host.getString(R.string.appearance_title))
                clickLabel(host.getString(R.string.appearance_light))
                await("actual persisted appearance and matching shell bars") { selectedThemeReady() }
                clickLabel(host.getString(R.string.btn_close))
                await("actual appearance dialog dismissed", stableSamples = 2) { uiNode(host.getString(R.string.appearance_system), false) == null }
                check(selectedThemeReady())
                clickLabel(host.getString(R.string.tab_snap_verify))
                await("actual English light manual title") { uiNode(host.getString(R.string.manual_photo_title), false) != null }
            }
            fun foreground(): Boolean = inspectResumedHost(language) === host
            val expectedNight = if (language == "ar") android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            check((host.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == expectedNight)
            await("actual selected shell appearance") { selectedThemeReady() }
            suspend fun checkpoint(stage: String) {
                await("foreground native boundary $stage") { foreground() && offline() }
                instrumentation.waitForIdleSync()
                device.waitForIdle()
                delay(350)
                check(foreground() && offline() && selectedThemeReady())
                assertNativeUnmapped(stage)
            }
            // Locate only the two pure-colored rectangles generated by this
            // fixture. Pixel readback is transient in memory, never exported.
            suspend fun syntheticPhotoCenters(): List<Pair<Int, Int>> {
                await("foreground synthetic photo") { foreground() && offline() }
                instrumentation.waitForIdleSync()
                device.waitForIdle()
                delay(350)
                val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val pixels = if (screen.config == Bitmap.Config.HARDWARE)
                    requireNotNull(screen.copy(Bitmap.Config.ARGB_8888, false)) else screen
                try {
                    check(pixels.width == 480 && pixels.height == 960)
                    val data = IntArray(pixels.width * pixels.height)
                    pixels.getPixels(data, 0, pixels.width, 0, 0, pixels.width, pixels.height)
                    fun bounds(blue: Boolean): android.graphics.Rect {
                        var left = pixels.width
                        var top = pixels.height
                        var right = -1
                        var bottom = -1
                        var count = 0
                        for (y in 150 until 850) for (x in 0 until pixels.width) {
                            val color = data[y * pixels.width + x]
                            val r = Color.red(color)
                            val g = Color.green(color)
                            val b = Color.blue(color)
                            if (g > 30 || (if (blue) b < 225 || r > 30 else r < 225 || b > 30)) continue
                            count++
                            left = minOf(left, x)
                            top = minOf(top, y)
                            right = maxOf(right, x)
                            bottom = maxOf(bottom, y)
                        }
                        val rect = android.graphics.Rect(left, top, right + 1, bottom + 1)
                        check(count >= 1000 && rect.width() >= 30 && rect.height() >= 45 &&
                            count >= 0.85 * rect.width() * rect.height()) { "Synthetic color rectangle not isolated" }
                        return rect
                    }
                    val blue = bounds(true)
                    val red = bounds(false)
                    check(blue.right < red.left && kotlin.math.abs(blue.top - red.top) <= 2 &&
                        kotlin.math.abs(blue.bottom - red.bottom) <= 2)
                    return listOf(blue, red).map { it.centerX() to it.centerY() }
                } finally {
                    if (pixels !== screen) pixels.recycle()
                    screen.recycle()
                }
            }
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_photo_title)).pkg(app.packageName)), 30_000))
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_camera_optional)).pkg(app.packageName)), 30_000))
            await("camera unavailable and import enabled", stableSamples = 2) {
                uiNode(host.getString(R.string.manual_enable_camera), true) != null &&
                    device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty() &&
                    device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty()
            }
            checkpoint("LAUNCH")
            // Each disabled destination is independently entered from the
            // verified manual Snap screen. Compose can expose the selected
            // semantics on a different node from its clickable merged parent.
            // An identical banner on two destinations must never act as stale
            // evidence for the second click.
            val manualTitle = host.getString(R.string.manual_photo_title)
            val unavailable = host.getString(R.string.manual_model_unavailable)
            fun navigationNodes(id: Int): List<UiObject2> {
                val label = host.getString(id)
                return device.findObjects(By.text(label).pkg(app.packageName)) +
                    device.findObjects(By.desc(label).pkg(app.packageName))
            }
            fun inNavigationBand(node: UiObject2): Boolean {
                val bounds = node.visibleBounds
                return !bounds.isEmpty && bounds.width() <= device.displayWidth / 2 &&
                    bounds.top >= device.displayHeight * 70 / 100
            }
            fun navigationTargets(id: Int): List<UiObject2> {
                val unique = linkedMapOf<String, UiObject2>()
                for (node in navigationNodes(id)) {
                    var target: UiObject2? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && inNavigationBand(target)) {
                        val bounds = target.visibleBounds
                        unique.putIfAbsent(bounds.flattenToString(), target)
                    }
                }
                return unique.values.toList()
            }
            suspend fun selectedSemanticsObserved(id: Int): Boolean = readFresh("navigation semantics") {
                navigationNodes(id).any { node ->
                    var ancestor: UiObject2? = node
                    var selected = false
                    repeat(6) {
                        val current = ancestor
                        if (current != null && current.isSelected && inNavigationBand(current)) selected = true
                        ancestor = current?.parent
                    }
                    selected
                }
            }
            suspend fun clickUniqueNavigation(id: Int) {
                var target: UiObject2? = null
                await("unique bottom navigation target " + host.getString(id)) {
                    val targets = navigationTargets(id)
                    target = targets.singleOrNull()?.takeIf { foreground() }
                    target != null
                }
                requireNotNull(target).click()
            }
            fun manualVisible() = uiNode(manualTitle, false) != null
            fun unavailableVisible() = uiNode(unavailable, false) != null
            suspend fun confirmSnap() {
                await("real Snap route, disabled banner absent", stableSamples = 2) {
                    foreground() && manualVisible() && !unavailableVisible()
                }
                check(vm.uiState.value.scanStatus == PhotoScanStatus.IDLE && emptyInventory())
            }
            val routeFailures = mutableListOf<String>()
            suspend fun verifyUnavailableRoute(id: Int, stage: String) {
                confirmSnap()
                val passed = try {
                    clickUniqueNavigation(id)
                    await("actual unavailable destination $stage", stableSamples = 2) {
                        // Both title absence and exact banner presence must be
                        // observed successfully in two consecutive samples.
                        foreground() && !manualVisible() && unavailableVisible()
                    }
                    true
                } catch (failure: AssertionError) {
                    Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ROUTE_FAILED $language $stage " +
                        "manual=${readFresh("manual visibility diagnostic") { manualVisible() }} " +
                        "banner=${readFresh("banner visibility diagnostic") { unavailableVisible() }} " +
                        "targetCount=${readFresh("navigation target diagnostic") { navigationTargets(id).size }} selected=${selectedSemanticsObserved(id)}")
                    routeFailures += stage
                    false
                }
                if (passed) {
                    Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ROUTE_TRANSITION $language $stage selectedSemantics=${selectedSemanticsObserved(id)}")
                    checkpoint(stage)
                }
                // Only continue independently if the actual manual screen is
                // visible again, never blindly issue a later interaction.
                clickUniqueNavigation(R.string.tab_snap_verify)
                confirmSnap()
            }
            verifyUnavailableRoute(R.string.tab_live_scan, "LIVE_DISABLED")
            verifyUnavailableRoute(R.string.tab_video_audit, "VIDEO_DISABLED")
            // The system Photo Picker is available as a text button, not a camera control.
            clickLabel(host.getString(R.string.btn_import_photo))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_PICKER_REACHED " + language)
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000))
            var thumbnailTarget: UiObject2? = null
            await("unique synthetic picker thumbnail") {
                thumbnailTarget = device.findObjects(thumbnail).singleOrNull()
                thumbnailTarget != null
            }
            requireNotNull(thumbnailTarget).click()
            await("actual picker manual review") { foreground() && vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW }
            val state = vm.uiState.value
            check(state.capturedBitmap?.width == 320 && state.capturedBitmap?.height == 240)
            check(state.isManualReview && state.visibleCount == 0 && state.telemetry.tileCount == 0 &&
                state.telemetry.rawBoxCount == 0 && state.telemetry.mergedBoxCount == 0 && state.telemetry.totalLatencyMs == 0f)
            check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null && emptyInventory())
            checkpoint("PICKER")
            // Zero manual markers are never an automatic result; require explicit dialog confirmation.
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            // Barcode form remains usable but does not offer an enabled camera scanner.
            clickLabel(host.getString(R.string.btn_link_barcode_sku))
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.sheet_barcode_title)).pkg(app.packageName)), 30_000))
            check(device.wait(Until.hasObject(By.clazz("android.widget.EditText").pkg(app.packageName)), 30_000))
            // Disabled Compose controls may be omitted from the accessibility tree; assert no enabled scanner instead.
            await("disabled barcode camera control absent", stableSamples = 2) {
                uiNode(host.getString(R.string.btn_toggle_camera), true) == null
            }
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
            }
            check(vm.uiState.value.visibleCount == 0)
            val centers = syntheticPhotoCenters()
            for ((index, point) in centers.withIndex()) {
                check(foreground() && offline())
                check(device.click(point.first, point.second))
                await("actual screen tap creates marker ${index + 1}") {
                    foreground() && vm.uiState.value.visibleCount == index + 1
                }
            }
            val tapped = vm.uiState.value.detections
            check(tapped.size == 2 && tapped.all { it.isManualMarker && it.score == 0f })
            check((tapped[0].x1 + tapped[0].x2) / 2f in 0.18f..0.35f)
            check((tapped[1].x1 + tapped[1].x2) / 2f in 0.56f..0.79f)
            check(tapped.all { (it.y1 + it.y2) / 2f in 0.40f..0.65f })
            instrumentation.runOnMainSync {
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 1)
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 2)
            }
            check(vm.uiState.value.detections.all { it.isManualMarker && it.score == 0f })
            await("actual manual count badge displays two", stableSamples = 2) {
                val label = uiNode(host.getString(R.string.manual_products_marked), false)
                label != null && label.parent?.findObject(By.text(Pattern.compile("[0-9]+"))) != null &&
                    label.parent?.findObject(By.text("2")) != null
            }
            check(emptyInventory())
            checkpoint("TWO_REAL_TAPS")
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_PICKER_AND_MARKERS " + language)
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            checkpoint("EXPLICIT_CONFIRM")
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
            checkpoint("LOCAL_SAVE")
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_DB_EXPORT " + language)
            // Proven gallery selector: Compose navigation may expose text rather than content-description.
            fun nodes(id: Int): List<UiObject2> = device.findObjects(By.text(host.getString(id)).pkg(app.packageName)) +
                device.findObjects(By.desc(host.getString(id)).pkg(app.packageName))
            fun visible(id: Int) = nodes(id).any { !it.visibleBounds.isEmpty }
            clickUniqueNavigation(R.string.tab_history)
            await("actual History route") { visible(R.string.history_title) }
            repeat(8) {
                if (!readFresh("manual History label visibility") { visible(R.string.manual_history_label) }) {
                    val x = device.displayWidth / 2
                    device.swipe(x, device.displayHeight * 66 / 100, x, device.displayHeight * 38 / 100, 18)
                    delay(200)
                }
            }
            await("actual manual History label", stableSamples = 2) { visible(R.string.manual_history_label) }
            checkpoint("HISTORY")
            clickLabel(host.getString(R.string.btn_export_share))
            await("actual export format sheet") { uiNode(host.getString(R.string.sheet_export_title), false) != null }
            checkpoint("EXPORT_MENU")
            device.pressBack()
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_EXPLICIT_LOCAL_SAVE_HISTORY_EXPORT " + language)
            check(!app.nativeEngine.modelReady.value && offline())
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_MANUAL_SAVE_VERIFIED " + language)
            check(routeFailures.isEmpty()) { "Unavailable destination transition failures: " + routeFailures.joinToString() }
        } finally {
            // The CI matrix creates a fresh disposable emulator per language and destroys it.
            // Android may conceal the row owner after Photo Picker access; never delete an
            // unverifiable media row. This fixture contains only the generated synthetic image.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
