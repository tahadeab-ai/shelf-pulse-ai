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
import android.view.MotionEvent
import android.view.InputDevice
import android.os.SystemClock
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

/** Physical gesture regression on owned synthetic photo; compact scroll, normal zoom, exact marker identity. */
@RunWith(AndroidJUnit4::class)
class ManualMarkerGestureRegressionFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun manualGestureRegression(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en" || language == "ar")
        val profile = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureProfile"))
        check(profile == "compact" || (profile == "normal" && language == "en"))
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
            fun navControl(label: String, stage: String): SemanticsNodeInteraction {
                compose.waitForIdle()
                val matcher = hasText(label, substring = false, ignoreCase = false) and hasClickAction() and isEnabled()
                val nodes = compose.onAllNodes(matcher).fetchSemanticsNodes()
                check(nodes.size == 1) { "No unique enabled $stage control; count=" + nodes.size }
                return compose.onNode(matcher).assertIsDisplayed().assertIsEnabled()
            }
            fun touchNav(control: SemanticsNodeInteraction, stage: String) {
                val bounds = control.fetchSemanticsNode().boundsInRoot
                check(bounds.width > 0f && bounds.height > 0f) { "Empty $stage bounds" }
                control.performTouchInput { click(center) }
                compose.waitForIdle()
            }
            fun heading(label: String, stage: String): SemanticsNodeInteraction {
                val matcher = hasText(label, substring = false, ignoreCase = false)
                var matches = -1
                try {
                    compose.waitUntil(timeoutMillis = 30_000L) {
                        matches = runCatching { compose.onAllNodes(matcher).fetchSemanticsNodes().size }.getOrDefault(-1)
                        matches == 1
                    }
                } catch (failure: Throwable) {
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MANUAL_NAV_TIMEOUT stage=$stage matches=$matches $lastStatus")
                    throw failure
                }
                return compose.onNode(matcher).assertIsDisplayed().also {
                    val bounds = it.fetchSemanticsNode().boundsInRoot
                    check(bounds.width > 0f && bounds.height > 0f)
                }
            }
            val englishHost = requireHost("en", "english-host")
            val host = if (language == "ar") {
                heading(englishHost.getString(R.string.manual_photo_title), "EN_SNAP")
                navControl(englishHost.getString(R.string.tab_snap_verify), "EN_SNAP").assertIsSelected()
                val enHistoryLabel = englishHost.getString(R.string.tab_history)
                touchNav(navControl(enHistoryLabel, "EN_HISTORY_BEFORE").assertIsNotSelected(), "EN_HISTORY")
                check(inspectResumedHost("en") === englishHost)
                val enTitle = heading(englishHost.getString(R.string.history_title), "EN_HISTORY")
                navControl(enHistoryLabel, "EN_HISTORY_AFTER").assertIsSelected()
                val enLanguage = navControl("English", "EN_LANGUAGE")
                check(enTitle.fetchSemanticsNode().boundsInRoot.center.x < enLanguage.fetchSemanticsNode().boundsInRoot.center.x)
                touchNav(enLanguage, "EN_TO_AR")
                val host = requireHost("ar", "arabic-host")
                activity = host
                check(host !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
                val arTitle = heading(host.getString(R.string.history_title), "AR_HISTORY")
                navControl(host.getString(R.string.tab_history), "AR_HISTORY_AFTER").assertIsSelected()
                val arLanguage = navControl("العربية", "AR_LANGUAGE")
                check(arTitle.fetchSemanticsNode().boundsInRoot.center.x > arLanguage.fetchSemanticsNode().boundsInRoot.center.x)
                val arSnapLabel = host.getString(R.string.tab_snap_verify)
                touchNav(navControl(arSnapLabel, "AR_SNAP_BEFORE").assertIsNotSelected(), "AR_SNAP")
                check(inspectResumedHost("ar") === host)
                navControl(arSnapLabel, "AR_SNAP_AFTER").assertIsSelected()
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MARKER_AR_ACTUAL_LANGUAGE_RTL ar")
                host
            } else englishHost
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
            check(compose.onAllNodes(hasTestTag("manual_review_scroll")).fetchSemanticsNodes().size == if (compact) 1 else 0)
            if (compact) check(compose.onAllNodes(pageScroll).fetchSemanticsNodes().size == 1)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_REVIEW_LAYOUT $language $profile scroll=$compact")
            fun page() = compose.onNode(pageScroll)
            fun offset(): Float {
                if (!compact) return 0f
                compose.waitForIdle()
                val range = page().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                return range.value().also { check(it.isFinite() && range.maxValue().isFinite() && range.maxValue() > 0f) }
            }
            fun setupScroll(delta: Float) {
                check(compact && foreground())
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
                    (!compact || (it.top >= 310 && it.bottom <= device.displayHeight - 180))
            }
            var initialImage: Rect? = null
            for (attempt in 0..16) {
                compose.waitForIdle()
                initialImage = stableImage()
                if (initialImage != null) break
                check(compact) { "Normal layout did not expose complete synthetic viewport" }
                val before = offset()
                setupScroll(96f * density)
                if (offset() <= before + 1f) break
            }
            val image = requireNotNull(initialImage) { "Unable to position complete synthetic viewport plus outside drag region" }
            val initialOffset = offset()
            check(!compact || initialOffset >= 160f) { "No room for controlled downward drag" }
            val initialPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(image.contains(initialPatch) && initialPatch.width() > 30 && initialPatch.height() > 30)
            check(!visibleText(R.string.btn_reset_zoom))
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_VIEWPORT_READY $language $profile offsetPx=$initialOffset image=$image patch=$initialPatch")
            fun restoreOffset() {
                val delta = initialOffset - offset()
                if (compact && kotlin.math.abs(delta) > 1f) setupScroll(delta)
                check(kotlin.math.abs(offset() - initialOffset) <= 2f)
                val restored = requireNotNull(stableImage())
                check(kotlin.math.abs(restored.top - image.top) <= 4 && kotlin.math.abs(restored.bottom - image.bottom) <= 4 &&
                    kotlin.math.abs(restored.left - image.left) <= 4 && kotlin.math.abs(restored.right - image.right) <= 4)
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
            if (compact) check(imageDelta <= -40f) { "Image drag failed to scroll: $imageDelta" }
            else check(imageDelta == 0f && !visibleText(R.string.btn_reset_zoom))
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_IMAGE_DRAG $language $profile result=" + (if (compact) "moved" else "normal-unzoomed") + " deltaPx=$imageDelta")
            restoreOffset()
            // Same direction, distance and starting page offset, but wholly
            // above the independently observed full image viewport.
            if (compact) {
                val outsideDelta = drag(x, image.top - 176, image.top - 16)
                check(outsideDelta <= -40f) { "Outside drag did not move actual scroll page: $outsideDelta" }
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_OUTSIDE_DRAG $language $profile result=moved deltaPx=$outsideDelta")
                restoreOffset()
            }
            check(!visibleText(R.string.btn_reset_zoom))
            val beforePinchPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(kotlin.math.abs(beforePinchPatch.centerX() - initialPatch.centerX()) <= 4 &&
                kotlin.math.abs(beforePinchPatch.centerY() - initialPatch.centerY()) <= 4)

            // Physical horizontal pinch on the owned synthetic image. Use
            // explicit touch pointer IDs and cancel if an injected sequence fails.
            fun pinch() {
                val downTime = SystemClock.uptimeMillis()
                val props = Array(2) { index -> MotionEvent.PointerProperties().apply {
                    id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                var active = 0
                fun event(action: Int, pointers: Int, radius: Float) {
                    val coords = Array(pointers) { i -> MotionEvent.PointerCoords().apply {
                        this.x = image.centerX() + if (i == 0) -radius else radius
                        this.y = image.centerY().toFloat()
                        pressure = 1f; size = 1f
                    } }
                    val motion = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, pointers,
                        props.copyOfRange(0, pointers), coords, 0, 0, 1f, 1f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { check(instrumentation.uiAutomation.injectInputEvent(motion, true)) }
                    finally { motion.recycle() }
                    SystemClock.sleep(20)
                }
                try {
                    event(MotionEvent.ACTION_DOWN, 1, 42f); active = 1
                    event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 42f); active = 2
                    for (step in 1..14) event(MotionEvent.ACTION_MOVE, 2, 42f + 5f * step)
                    event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 112f); active = 1
                    event(MotionEvent.ACTION_UP, 1, 112f); active = 0
                } finally {
                    if (active > 0) runCatching { event(MotionEvent.ACTION_CANCEL, active, 42f) }
                }
            }
            check(foreground())
            pinch()
            await("physical pinch exposes Reset Zoom") { foreground() && visibleText(R.string.btn_reset_zoom) }
            check(kotlin.math.abs(offset() - initialOffset) <= 2f)
            val zoomedPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(zoomedPatch.width() >= initialPatch.width() * 1.5f &&
                zoomedPatch.height() >= initialPatch.height() * 1.5f)
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PINCH_ZOOMED $language $profile patch=$zoomedPatch")
            val panDelta = drag(x, image.centerY() + 70, image.centerY() - 70)
            check(kotlin.math.abs(panDelta) <= 2f && visibleText(R.string.btn_reset_zoom))
            val pannedPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(pannedPatch.centerY() <= zoomedPatch.centerY() - 30)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_ZOOMED_PAN $language $profile pageDeltaPx=$panDelta patch=$pannedPatch")
            unchanged()
            val reset = compose.onNode(hasText(host.getString(R.string.btn_reset_zoom), substring = false) and hasClickAction())
            reset.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val resetBounds = reset.fetchSemanticsNode().boundsInRoot
            check(resetBounds.width > 0f && resetBounds.height > 0f)
            reset.performTouchInput { click(center) }
            await("actual reset removed zoom control") { foreground() && !visibleText(R.string.btn_reset_zoom) }
            restoreOffset()
            val resetPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(kotlin.math.abs(resetPatch.centerY() - initialPatch.centerY()) <= 4 &&
                kotlin.math.abs(resetPatch.centerX() - initialPatch.centerX()) <= 4 &&
                kotlin.math.abs(resetPatch.width() - initialPatch.width()) <= 4 &&
                kotlin.math.abs(resetPatch.height() - initialPatch.height()) <= 4)
            unchanged()
            if (compact) {
                val resetDrag = drag(x, image.centerY() - 80, image.centerY() + 80)
                check(resetDrag <= -40f)
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_RESET_SCROLL $language $profile deltaPx=$resetDrag")
                restoreOffset()
            } else Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_RESET_NORMAL $language $profile")
            fun pageControl(label: Int): SemanticsNodeInteraction {
                val baseMatcher = hasText(host.getString(label), substring = false) and hasClickAction() and isEnabled()
                val matcher = if (compact) baseMatcher and hasAnyAncestor(pageScroll) else baseMatcher
                check(compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1)
                val control = compose.onNode(matcher)
                if (compact) control.performScrollTo()
                compose.waitForIdle()
                check(foreground())
                return control
            }

            // Check the actual clipped semantic bounds as well as the nominal
            // layout bounds. A partly clipped 48dp control is not acceptable.
            fun require48(control: SemanticsNodeInteraction, stage: String) {
                val full = runCatching { control.getUnclippedBoundsInRoot() }.getOrNull()
                val visible = runCatching { control.fetchSemanticsNode().boundsInRoot }.getOrNull()
                try {
                    control.assertIsDisplayed().assertIsEnabled()
                    val requiredPx = 48f * density
                    check(full != null && visible != null)
                    val fullW = (full.right - full.left).value
                    val fullH = (full.bottom - full.top).value
                    check(fullW >= 48f && fullH >= 48f &&
                        visible.width >= requiredPx - .5f && visible.height >= requiredPx - .5f &&
                        kotlin.math.abs(visible.width / density - fullW) <= 1f &&
                        kotlin.math.abs(visible.height / density - fullH) <= 1f) {
                        "Compact target clipped or too small: $stage"
                    }
                } catch (failure: Throwable) {
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_COMPACT_TARGET_FAIL stage=$stage fullDp=$full visiblePx=$visible " +
                        "fontScale=" + config.fontScale + " " + lastStatus)
                    throw failure
                }
            }
            fun selectedControl(label: Int, stage: String) {
                val control = pageControl(label)
                require48(control, stage)
                control.assertHasClickAction().assertIsSelected()
            }
            selectedControl(R.string.manual_marker_add, "add-mode")
            val initialReviewControl = pageControl(R.string.manual_marker_review)
            require48(initialReviewControl, "review-mode")
            initialReviewControl.assertIsNotSelected().assertHasClickAction()
            require48(pageControl(R.string.manual_marker_controls), "marker-controls")
            marker("MARKER_CONTROLS_REACHABLE")


            fun sameDraft(expected: List<DetectionResult>, mode: ManualMarkerMode): Boolean {
                val state = vm.uiState.value
                return state.generation == first.generation && state.capturedBitmap === first.capturedBitmap &&
                    state.detections == expected && state.manualMarkerMode == mode &&
                    state.visibleCount == expected.count { !it.isExcluded } && state.isManualReview
            }
            fun dialogControl(label: String): SemanticsNodeInteraction =
                compose.onNode(hasText(label, substring = false) and hasClickAction() and hasAnyAncestor(isDialog()))
            fun dialogVisible(): Boolean = runCatching {
                dialogControl(host.getString(R.string.manual_marker_close)).assertIsDisplayed()
                true
            }.getOrDefault(false)

            fun clickDialog(label: String, stage: String) {
                val control = dialogControl(label)
                require48(control, stage)
                control.assertHasClickAction().performTouchInput { click(center) }
                compose.waitForIdle()
            }
            suspend fun openControls() {
                val control = pageControl(R.string.manual_marker_controls)
                require48(control, "open-marker-controls")
                control.performTouchInput { click(center) }
                stage("marker-dialog-visible") { dialogVisible() }
                require48(dialogControl(host.getString(R.string.manual_marker_close)), "dialog-close")
            }
            fun field(label: Int): SemanticsNodeInteraction {
                val text = host.getString(label)
                val matcher = hasSetTextAction() and hasAnyAncestor(isDialog()) and
                    (hasText(text, substring = false) or hasAnyDescendant(hasText(text, substring = false)))
                return compose.onNode(matcher)
            }
            fun enter(label: Int, value: String, stage: String) {
                val control = field(label)
                control.performScrollTo()
                require48(control, stage)
                control.performTouchInput { click(center) }
                control.assertIsFocused()
                control.performTextClearance()
                control.performTextInput(value)
                compose.waitForIdle()
                check(control.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == value)
            }
            suspend fun closeControls() {
                clickDialog(host.getString(R.string.manual_marker_close), "close-marker-dialog")
                stage("dialog-closed") { foreground() && !dialogVisible() }
            }
            fun countIs(n: Int): Boolean = vm.uiState.value.visibleCount == n


            fun focusedRoot(): View? = WindowInspector.getGlobalWindowViews().filter {
                it.isAttachedToWindow && it.hasWindowFocus() && it.visibility == View.VISIBLE
            }.singleOrNull()
            fun imeVisible(): Boolean? {
                var visible: Boolean? = null
                instrumentation.runOnMainSync {
                    visible = focusedRoot()?.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                }
                return visible
            }
            suspend fun hideDialogIme() {
                check(foreground() && dialogVisible())
                await("compact-focused-dialog-root") { imeVisible() != null }
                if (imeVisible() == true) {
                    // Test-only IME dismissal for reaching the real confirm
                    // button. No system-keyboard-specific success is claimed.
                    instrumentation.runOnMainSync {
                        val root = requireNotNull(focusedRoot())
                        requireNotNull(root.windowInsetsController).hide(WindowInsets.Type.ime())
                    }
                }
                await("compact-ime-hidden-dialog-retained") { imeVisible() == false && dialogVisible() }
            }
            val xEntry = if (language == "ar") "٠" else "0"
            val yEntry = if (language == "ar") "۱۰۰۰۰" else "10000"
            openControls()
            // Scroll only the actual owned dialog editor ancestors. Never swipe
            // the unscrollable image/marker canvas to find a hidden control.
            enter(R.string.manual_marker_x, xEntry, "x-field")
            enter(R.string.manual_marker_y, yEntry, "y-field")
            hideDialogIme()
            check(field(R.string.manual_marker_x).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == xEntry &&
                field(R.string.manual_marker_y).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == yEntry &&
                sameDraft(emptyList(), ManualMarkerMode.ADD) && emptyInventory())
            clickDialog(host.getString(R.string.manual_marker_add_point), "add-point-confirm")
            await("compact-boundary-added") { countIs(1) && vm.uiState.value.detections.size == 1 }
            val one = vm.uiState.value.detections.toList()
            val boundaryMarker = one.single()
            check(boundaryMarker.isManualMarker && !boundaryMarker.isExcluded && boundaryMarker.x1 == 0f &&
                boundaryMarker.x2 == .025f && boundaryMarker.y1 == .975f && boundaryMarker.y2 == 1f &&
                sameDraft(one, ManualMarkerMode.ADD) && emptyInventory())
            closeControls()
            check(sameDraft(one, ManualMarkerMode.ADD))
            marker("ADD_BOUNDARY_ENTERED")

            val review = pageControl(R.string.manual_marker_review)
            require48(review, "review-mode-after-add")
            review.performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review, "review-mode-selected")
            check(sameDraft(one, ManualMarkerMode.REVIEW))
            openControls()
            val pointLabel = host.getString(R.string.manual_marker_center, 0, 10000)
            check(pointLabel.startsWith(if (language == "ar") "النقطة:" else "Point:"))
            fun scrollReview(label: String, clickable: Boolean): SemanticsNodeInteraction {
                check(foreground() && dialogVisible())
                val listMatcher = hasScrollAction() and hasScrollToIndexAction() and hasAnyAncestor(isDialog())
                check(compose.onAllNodes(listMatcher).fetchSemanticsNodes().size == 1)
                val text = hasText(label, substring = false) and hasAnyAncestor(isDialog())
                val wanted = if (clickable) text and hasClickAction() else text
                compose.onNode(listMatcher).performScrollToNode(wanted)
                compose.waitForIdle()
                check(compose.onAllNodes(wanted).fetchSemanticsNodes().size == 1)
                return compose.onNode(wanted).assertIsDisplayed()
            }
            val labelNode = scrollReview(pointLabel, false)
            val labelFull = labelNode.getUnclippedBoundsInRoot()
            val labelVisible = labelNode.fetchSemanticsNode().boundsInRoot
            check(kotlin.math.abs(labelVisible.width / density - (labelFull.right - labelFull.left).value) <= 1f &&
                kotlin.math.abs(labelVisible.height / density - (labelFull.bottom - labelFull.top).value) <= 1f)
            val exclude = host.getString(R.string.manual_marker_exclude_number, 1)
            val restore = host.getString(R.string.manual_marker_restore_number, 1)
            require48(scrollReview(exclude, true), "review-exclude")
            clickDialog(exclude, "review-exclude-click")
            val excluded = listOf(boundaryMarker.copy(isExcluded = true))
            await("compact-exact-marker-excluded") { sameDraft(excluded, ManualMarkerMode.REVIEW) }
            check(emptyInventory())
            require48(scrollReview(restore, true), "review-restore")
            clickDialog(restore, "review-restore-click")
            await("compact-exact-marker-restored") { sameDraft(one, ManualMarkerMode.REVIEW) }
            check(emptyInventory())
            closeControls()
            check(sameDraft(one, ManualMarkerMode.REVIEW))
            marker("REVIEW_IDENTITY_RESTORED")

            // The changed gesture recognizer shares the actual canvas with
            // detectTapGestures. Exercise physical canvas edits as well as
            // the coordinate dialog. Never reuse an old screen coordinate:
            // changing mode/count can move or resize the visible image.
            suspend fun locateCurrentCanvas(): Rect {
                for (attempt in 0..16) {
                    check(foreground() && !visibleText(R.string.btn_reset_zoom))
                    stableImage()?.let { return it }
                    check(compact) { "Normal review did not expose a complete current image" }
                    val current = pixelBounds(Color.MAGENTA)
                    val before = offset()
                    setupScroll(if (current != null && current.top < 310) -96f * density else 96f * density)
                    check(kotlin.math.abs(offset() - before) > 1f) { "Could not expose the current canvas" }
                }
                error("Could not locate full current canvas within the bounded scroll")
            }
            suspend fun tapCurrentCanvasCenter() {
                val canvas = locateCurrentCanvas()
                check(canvas.width() >= 300 && canvas.height() >= 300 &&
                    canvas.centerX() in 0 until device.displayWidth && canvas.centerY() in 0 until device.displayHeight)
                check(foreground() && compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
                check(device.click(canvas.centerX(), canvas.centerY()))
                compose.waitForIdle()
                check(foreground())
            }
            val addAgain = pageControl(R.string.manual_marker_add)
            require48(addAgain, "canvas-enter-add")
            addAgain.assertIsNotSelected().performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_add, "canvas-add-selected")
            check(sameDraft(one, ManualMarkerMode.ADD) && emptyInventory())
            val freshCanvas = locateCurrentCanvas()
            val freshPatch = requireNotNull(pixelBounds(Color.CYAN))
            check(freshCanvas.contains(freshPatch) &&
                kotlin.math.abs(freshCanvas.centerX() - freshPatch.centerX()) <= 4 &&
                kotlin.math.abs(freshCanvas.centerY() - freshPatch.centerY()) <= 4)
            tapCurrentCanvasCenter()
            await("physical canvas center added") { countIs(2) && vm.uiState.value.detections.size == 2 }
            val two = vm.uiState.value.detections.toList()
            val centerMarker = two.single { it.id != boundaryMarker.id }
            check(two.single { it.id == boundaryMarker.id } == boundaryMarker &&
                centerMarker.id != boundaryMarker.id && centerMarker.isManualMarker && !centerMarker.isExcluded &&
                kotlin.math.abs(centerMarker.centerX - .5f) <= .015f &&
                kotlin.math.abs(centerMarker.centerY - .5f) <= .015f &&
                sameDraft(two, ManualMarkerMode.ADD) && emptyInventory())
            tapCurrentCanvasCenter()
            // The actual duplicate toast is short-lived; allow it to leave
            // before re-locating image pixels for the next physical action.
            delay(2200)
            check(sameDraft(two, ManualMarkerMode.ADD) && emptyInventory())
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_CANVAS_ADD_DUPLICATE $language $profile")

            val reviewAgain = pageControl(R.string.manual_marker_review)
            require48(reviewAgain, "canvas-enter-review")
            reviewAgain.assertIsNotSelected().performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review, "canvas-review-selected")
            check(sameDraft(two, ManualMarkerMode.REVIEW) && emptyInventory())
            tapCurrentCanvasCenter()
            val centerExcluded = two.map { if (it.id == centerMarker.id) it.copy(isExcluded = true) else it }
            await("physical canvas center excluded by ID") { sameDraft(centerExcluded, ManualMarkerMode.REVIEW) }
            check(emptyInventory() && vm.uiState.value.visibleCount == 1)
            tapCurrentCanvasCenter()
            await("physical canvas center restored by ID") { sameDraft(two, ManualMarkerMode.REVIEW) }
            check(emptyInventory() && vm.uiState.value.visibleCount == 2 &&
                vm.uiState.value.detections.single { it.id == boundaryMarker.id } == boundaryMarker &&
                vm.uiState.value.detections.single { it.id == centerMarker.id } == centerMarker)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_CANVAS_IDENTITY $language $profile")
            check(vm.pickerOutstanding.value == null && emptyInventory() && nativeUnmapped() && offline() &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled)
            check(kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
            marker("NO_SAVE")
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_NO_SAVE $language $profile")
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
