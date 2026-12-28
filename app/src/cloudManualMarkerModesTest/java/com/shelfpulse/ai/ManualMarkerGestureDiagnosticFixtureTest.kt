package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Build
import android.os.Environment
import android.view.View
import android.graphics.Rect
import androidx.compose.ui.semantics.SemanticsActions
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.ManualMarkerMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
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

/** Diagnostic only: actual physical one-finger drag and pinch on synthetic photo versus owned scroll page. */
@RunWith(AndroidJUnit4::class)
class ManualMarkerGestureDiagnosticFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun compactManualGestureDiagnostic(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en" || language == "ar")
        val profile = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureProfile"))
        check(profile == "compact" && language == "en")
        val compact = profile == "compact"
        val expectedFont = if (compact) 2f else 1f
        val expectedWidth = if (compact) 360 else 480
        val expectedHeight = if (compact) 640 else 960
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
            return network.activeNetwork == null
        }
        suspend fun await(label: String, predicate: suspend () -> Boolean) {
            try { withTimeout(45_000) { while (true) {
                val ready = try { predicate() } catch (_: androidx.test.uiautomator.StaleObjectException) { false }
                if (ready) break
                delay(50)
            } } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(label, e) }
        }
        await("fixture offline") { offline() }
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        // Test-owned unique square; bright center patch permits actual pan evidence.
        val bitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.MAGENTA)
            drawRect(272f, 272f, 368f, 368f, android.graphics.Paint().apply { color = Color.CYAN })
        }
        val png = ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        bitmap.recycle()
        val resolver = app.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var activity: MainActivity? = null
        val createdRows = mutableListOf<Pair<android.net.Uri, String>>()
        fun assertOwnedRow(row: Pair<android.net.Uri, String>) {
            requireNotNull(resolver.query(row.first, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == app.packageName && it.getString(1) == row.second && !it.moveToNext())
            }
        }
        fun createRow(suffix: String, bytes: ByteArray): Pair<android.net.Uri, String> {
            check(createdRows.size < 2 && createdRows.none { it.second.endsWith("-$suffix.png") })
            val name = "shelfpulse-gallery-fixture-$language-$suffix.png"
            val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse gallery QA")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }))
            val row = uri to name
            createdRows += row
            assertOwnedRow(row)
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            assertOwnedRow(row)
            return row
        }
        try {
            // First fixture-owned, independently generated valid photo.
            createRow("valid", png)
            // Establish English in both disposable runners. The prior shell-only
            // Arabic setup could leave the resumed Activity English; switch in-app
            // through the real History control, as proven by the earlier Arabic fixture.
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
                val foregroundPackage = device.currentPackageName
                val packageMatches = foregroundPackage == app.packageName
                val offlineNow = offline()
                lastStatus = "lifecycle=$lifecycle locale=$locale rtl=$rtl destroyed=$destroyed packageMatches=$packageMatches foregroundPackage=$foregroundPackage offline=$offlineNow"
                return actual.takeIf { packageMatches && offlineNow }
            }
            suspend fun requireHost(wantedLanguage: String, stage: String): MainActivity = try {
                await(stage) {
                    readyHost = inspectResumedHost(wantedLanguage); readyHost != null
                }
                requireNotNull(readyHost)
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MANUAL_HOST_DIAGNOSTIC stage=$stage $lastStatus " +
                    "localeManagerMatches=" + (localeManager.applicationLocales.get(0)?.language == wantedLanguage))
                throw failure
            }
            val englishHost = requireHost("en", "english-host")
            val host = englishHost
            activity = host
            val config = host.resources.configuration
            val density = host.resources.displayMetrics.density
            check(Build.VERSION.SDK_INT == 35 && host.resources.displayMetrics.densityDpi == 320 &&
                density == 2f && device.displayWidth == 2 * expectedWidth && device.displayHeight == 2 * expectedHeight &&
                kotlin.math.abs(config.fontScale - expectedFont) < .001f &&
                config.screenWidthDp == expectedWidth && config.screenHeightDp in 1..expectedHeight &&
                config.locales.get(0)?.language == language &&
                config.layoutDirection == (if (language == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR))
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_COMPACT_CONFIG $language profile=$profile displayDp=${expectedWidth}x${expectedHeight} fontScale=" +
                config.fontScale + " appWidthDp=" + config.screenWidthDp + " appHeightDp=" + config.screenHeightDp)
            fun visibleText(label: Int): Boolean = runCatching {
                val matcher = hasText(host.getString(label), substring = false, ignoreCase = false)
                val merged = compose.onAllNodes(matcher).fetchSemanticsNodes()
                val unmerged = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
                val node = when {
                    merged.size == 1 -> compose.onNode(matcher)
                    merged.isEmpty() && unmerged.size == 1 -> compose.onNode(matcher, useUnmergedTree = true)
                    else -> return@runCatching false
                }
                node.assertIsDisplayed()
                true
            }.getOrDefault(false)
            fun enabledControl(label: Int): SemanticsNodeInteraction {
                val matcher = hasText(host.getString(label), substring = false, ignoreCase = false) and
                    hasClickAction() and isEnabled()
                return compose.onNode(matcher)
            }
            await("actual localized manual title") { visibleText(R.string.manual_photo_title) }
            enabledControl(R.string.tab_snap_verify).assertIsDisplayed().assertIsEnabled().assertIsSelected()
            activity = host
            fun foreground(): Boolean = inspectResumedHost(language) === host
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            await("actual localized camera optional message") { visibleText(R.string.manual_camera_optional) }
            enabledControl(R.string.manual_enable_camera).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            check(device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            check(device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            fun marker(key: String) { Log.i("ShelfPulseMarkerQA", "SHELFPULSE_COMPACT_" + key + " " + language) }
            fun nativeUnmapped() = java.io.File("/proc/self/maps").useLines { lines ->
                lines.none { it.contains("lib_shelfpulse_native.so") }
            }
            check(java.io.File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
            check(nativeUnmapped())
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            fun controlDisplayed(label: Int): Boolean = runCatching {
                enabledControl(label).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                true
            }.getOrDefault(false)
            fun diagnostic(stage: String) {
                val currentHost = inspectResumedHost(language)
                val state = vm.uiState.value
                val image = state.capturedBitmap
                val sameHost = currentHost === host
                val saveMatcher = hasText(host.getString(R.string.btn_save_session), substring = false, ignoreCase = false) and
                    hasClickAction() and isEnabled()
                val saveNodes = if (sameHost) runCatching {
                    compose.onAllNodes(saveMatcher).fetchSemanticsNodes().size
                }.getOrDefault(-1) else -1
                val saveBounds = if (sameHost && saveNodes == 1) runCatching {
                    val b = compose.onNode(saveMatcher).getUnclippedBoundsInRoot()
                    "widthDp=" + (b.right - b.left).value + " heightDp=" + (b.bottom - b.top).value
                }.getOrDefault("boundsUnknown") else "boundsUnknown"
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MANUAL_STAGE_DIAGNOSTIC stage=$stage " +
                    "sameHost=$sameHost $lastStatus scan=" + state.scanStatus.name +
                    " generation=" + state.generation + " bitmap=" + (image != null) +
                    " recycled=" + (image?.isRecycled ?: false) +
                    " width=" + (image?.takeUnless { it.isRecycled }?.width ?: 0) +
                    " height=" + (image?.takeUnless { it.isRecycled }?.height ?: 0) +
                    " pickerOutstanding=" + (vm.pickerOutstanding.value != null) +
                    " importFailure=" + (sameHost && visibleText(R.string.snap_import_failed)) +
                    " reselect=" + (sameHost && visibleText(R.string.snap_picker_reselect)) +
                    " enabledSaveNodes=$saveNodes saveDisplayed=" +
                    (sameHost && controlDisplayed(R.string.btn_save_session)) + " $saveBounds")
            }
            suspend fun stage(label: String, predicate: suspend () -> Boolean) {
                try { await(label, predicate) }
                catch (failure: AssertionError) { diagnostic(label); throw failure }
            }
            suspend fun openPicker() {
                stage("import-control") { foreground() && controlDisplayed(R.string.btn_import_photo) }
                enabledControl(R.string.btn_import_photo).performTouchInput { click(center) }
                stage("picker-foreground") { device.currentPackageName != app.packageName &&
                    vm.pickerOutstanding.value != null }
            }
            fun physicalThumbnail(target: UiObject2) {
                val bounds = target.visibleBounds
                check(bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.centerX() in 0 until device.displayWidth && bounds.centerY() in 0 until device.displayHeight)
                check(device.click(bounds.centerX(), bounds.centerY()))
            }
            suspend fun requireReview(prefix: String, priorGeneration: Long, width: Int, height: Int) {
                stage("$prefix-return-host") { foreground() }
                stage("$prefix-review-state") { foreground() &&
                    vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW }
                stage("$prefix-bitmap-generation") {
                    val state = vm.uiState.value
                    val image = state.capturedBitmap
                    foreground() && state.generation == priorGeneration + 1 &&
                        image != null && !image.isRecycled && image.width == width && image.height == height &&
                        vm.pickerOutstanding.value == null
                }
                stage("$prefix-manual-commit-eligible") { foreground() && vm.uiState.value.canCommitReview }
            }
            val initialGeneration = vm.uiState.value.generation
            openPicker()
            stage("single-provider-thumbnail") { device.findObjects(thumbnail).size == 1 &&
                device.currentPackageName != app.packageName }
            physicalThumbnail(device.findObjects(thumbnail).single())
            requireReview("first", initialGeneration, 640, 640)
            val first = vm.uiState.value
            check(first.capturedBitmap?.width == 640 && first.capturedBitmap?.height == 640 &&
                first.visibleCount == 0 && first.detections.isEmpty() && emptyInventory())
            marker("ACTUAL_PICKER_REVIEW_READY")
            val pageScroll = hasTestTag("manual_review_scroll") and hasScrollAction()
            check(compose.onAllNodes(pageScroll).fetchSemanticsNodes().size == 1)
            fun page() = compose.onNode(pageScroll)
            fun offset(): Float {
                compose.waitForIdle()
                val range = page().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                return range.value().also { check(it.isFinite() && range.maxValue().isFinite() && range.maxValue() > 0f) }
            }
            fun setupScroll(delta: Float) {
                check(foreground())
                page().performSemanticsAction(SemanticsActions.ScrollBy) { action -> action(0f, delta) }
                compose.waitForIdle()
            }
            suspend fun unchanged() {
                val state = vm.uiState.value
                check(foreground() && state.generation == first.generation &&
                    state.capturedBitmap === first.capturedBitmap && state.detections == first.detections &&
                    state.visibleCount == 0 && state.manualMarkerMode == ManualMarkerMode.ADD &&
                    state.isManualReview && state.canCommitReview && vm.pickerOutstanding.value == null &&
                    emptyInventory() && nativeUnmapped() && offline())
                check(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
            }
            fun pixelBounds(color: Int): Rect? {
                check(foreground())
                val raw = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val screenshot = if (raw.config == Bitmap.Config.HARDWARE) {
                    requireNotNull(raw.copy(Bitmap.Config.ARGB_8888, false)).also { raw.recycle() }
                } else raw
                try {
                    check(screenshot.width == device.displayWidth && screenshot.height == device.displayHeight)
                    val pixels = IntArray(screenshot.width * screenshot.height)
                    screenshot.getPixels(pixels, 0, screenshot.width, 0, 0, screenshot.width, screenshot.height)
                    var left = screenshot.width; var top = screenshot.height; var right = -1; var bottom = -1
                    var count = 0
                    for (y in 0 until screenshot.height step 2) for (x in 0 until screenshot.width step 2) {
                        val pixel = pixels[y * screenshot.width + x]
                        if (kotlin.math.abs(Color.red(pixel) - Color.red(color)) <= 4 &&
                            kotlin.math.abs(Color.green(pixel) - Color.green(color)) <= 4 &&
                            kotlin.math.abs(Color.blue(pixel) - Color.blue(color)) <= 4) {
                            left = minOf(left, x); right = maxOf(right, x)
                            top = minOf(top, y); bottom = maxOf(bottom, y); count++
                        }
                    }
                    if (count < 200) return null
                    val rect = Rect(left, top, right + 2, bottom + 2)
                    // A color match must be a large, coherent rendered rectangle,
                    // not a stray status/icon pixel or arbitrary screen coordinate.
                    check(count * 4 >= rect.width() * rect.height() * .90f)
                    return rect
                } finally { screenshot.recycle() }
            }
            fun stableImage(): Rect? = pixelBounds(Color.MAGENTA)?.takeIf {
                it.width() >= 300 && it.height() >= 300 &&
                    kotlin.math.abs(it.width() - it.height()) <= 8 &&
                    it.top >= 310 && it.bottom <= device.displayHeight - 180
            }
            var initialImage: Rect? = null
            for (attempt in 0..16) {
                compose.waitForIdle()
                initialImage = stableImage()
                if (initialImage != null) break
                val before = offset()
                setupScroll(96f * density)
                if (offset() <= before + 1f) break
            }
            val image = requireNotNull(initialImage) { "Unable to position complete synthetic viewport plus outside drag region" }
            val initialOffset = offset()
            check(initialOffset >= 160f) { "No room for controlled downward drag" }
            val initialPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(image.contains(initialPatch) && initialPatch.width() > 30 && initialPatch.height() > 30)
            check(!visibleText(R.string.btn_reset_zoom))
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_VIEWPORT_READY offsetPx=$initialOffset image=$image patch=$initialPatch")
            fun restoreOffset() {
                val delta = initialOffset - offset()
                if (kotlin.math.abs(delta) > 1f) setupScroll(delta)
                check(kotlin.math.abs(offset() - initialOffset) <= 2f)
                val restored = requireNotNull(stableImage())
                check(kotlin.math.abs(restored.top - image.top) <= 4 && kotlin.math.abs(restored.bottom - image.bottom) <= 4)
            }
            suspend fun drag(x: Int, fromY: Int, toY: Int): Float {
                check(foreground() && x in 0 until device.displayWidth && fromY in 0 until device.displayHeight &&
                    toY in 0 until device.displayHeight && kotlin.math.abs(fromY - toY) >= 120)
                val before = offset()
                check(device.swipe(x, fromY, x, toY, 40))
                compose.waitForIdle()
                delay(500)
                val moved = offset() - before
                unchanged()
                return moved
            }
            // First actual one-finger downward drag wholly inside the rendered
            // synthetic bitmap. No test semantics simulate the drag.
            val x = image.centerX()
            val imageDelta = drag(x, image.centerY() - 80, image.centerY() + 80)
            val imageResult = when {
                kotlin.math.abs(imageDelta) <= 2f -> "blocked"
                imageDelta <= -40f -> "moved"
                else -> error("Ambiguous image drag delta: $imageDelta")
            }
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_IMAGE_DRAG result=$imageResult deltaPx=$imageDelta")
            restoreOffset()
            // Same direction, distance and starting page offset, but wholly
            // above the independently observed full image viewport.
            val outsideDelta = drag(x, image.top - 176, image.top - 16)
            check(outsideDelta <= -40f) { "Outside drag did not move actual scroll page: $outsideDelta" }
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_OUTSIDE_DRAG result=moved deltaPx=$outsideDelta")
            restoreOffset()
            check(!visibleText(R.string.btn_reset_zoom))

            check(vm.pickerOutstanding.value == null && emptyInventory() && nativeUnmapped() && offline() &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled)
            check(kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_NO_SAVE")
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
