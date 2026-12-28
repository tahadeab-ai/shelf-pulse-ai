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
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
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

/** Fresh offline API35 emulator, real picker and physical manual marker taps. */
@RunWith(AndroidJUnit4::class)
class ManualMarkerModesFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun adjacentMarkersAndReviewModes(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en")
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
        // 4:1 image on the doubled physical-density emulator. The target
        // is (600,150), blue is (624,150), red is (600,161).
        // Normalized distances (.020 vs .03667) select blue, but pixel
        // distances (24 vs 11) select red, with a conservative rounding margin.
        val bitmap = Bitmap.createBitmap(1200, 300, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(620f, 146f, 628f, 154f, Paint().apply { color = Color.BLUE })
            drawRect(596f, 157f, 604f, 165f, Paint().apply { color = Color.RED })
            drawRect(597f, 147f, 603f, 153f, Paint().apply { color = Color.MAGENTA })
            // Remote anchors outside both marker circles; known separation is 600 x 150 pixels.
            drawRect(294f, 69f, 306f, 81f, Paint().apply { color = Color.CYAN })
            drawRect(894f, 219f, 906f, 231f, Paint().apply { color = Color.YELLOW })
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
            // Locale was selected by the disposable emulator shell before launch.
            // This fixture proves actual localized layout, not the History language-switch flow.
            check(localeManager.applicationLocales.get(0)?.language == language)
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
            val host = try {
                await("actual localized manual Activity foreground") {
                    readyHost = inspectResumedHost(language); readyHost != null
                }
                requireNotNull(readyHost)
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MANUAL_HOST_DIAGNOSTIC " + lastStatus)
                throw failure
            }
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
            fun marker(key: String) { Log.i("ShelfPulseMarkerQA", "SHELFPULSE_MARKER_" + key + " " + language) }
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
                stage("$prefix-save-visible") { foreground() && controlDisplayed(R.string.btn_save_session) }
            }
            val initialGeneration = vm.uiState.value.generation
            openPicker()
            stage("single-provider-thumbnail") { device.findObjects(thumbnail).size == 1 &&
                device.currentPackageName != app.packageName }
            physicalThumbnail(device.findObjects(thumbnail).single())
            requireReview("first", initialGeneration, 1200, 300)
            val first = vm.uiState.value
            check(first.capturedBitmap?.width == 1200 && first.capturedBitmap?.height == 300 &&
                first.visibleCount == 0 && first.detections.isEmpty() && emptyInventory())
            marker("ACTUAL_PICKER_REVIEW_READY")
            fun node(label: Int) = compose.onNodeWithText(host.getString(label), substring = false)
            fun selectedControl(label: Int) {
                val control = node(label)
                control.assertIsDisplayed().assertIsEnabled().assertHasClickAction().assertIsSelected()
                val bounds = control.getUnclippedBoundsInRoot()
                check(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp) { "Actual marker mode touch target too small" }
            }
            selectedControl(R.string.manual_marker_add)
            node(R.string.manual_marker_review).assertIsNotSelected()
            marker("ADD_SELECTED_48DP")
            data class PixelPoint(val x: Int, val y: Int)
            data class ImagePoints(val blue: PixelPoint, val red: PixelPoint, val target: PixelPoint,
                                   val firstAnchor: PixelPoint, val secondAnchor: PixelPoint)
            fun isBlue(pixel: Int) = Color.blue(pixel) > 220 && Color.red(pixel) < 35 && Color.green(pixel) < 35
            fun isRed(pixel: Int) = Color.red(pixel) > 220 && Color.green(pixel) < 35 && Color.blue(pixel) < 35
            fun isGreen(pixel: Int) = Color.green(pixel) > 220 && Color.red(pixel) < 35 && Color.blue(pixel) < 35
            fun isMagenta(pixel: Int) = Color.red(pixel) > 220 && Color.blue(pixel) > 220 && Color.green(pixel) < 35
            fun isCyan(pixel: Int) = Color.green(pixel) > 220 && Color.blue(pixel) > 220 && Color.red(pixel) < 35
            fun isYellow(pixel: Int) = Color.red(pixel) > 220 && Color.green(pixel) > 220 && Color.blue(pixel) < 35
            // Require the complete saturated-color footprint to be one compact patch,
            // rather than guessing a screen coordinate or selecting an app control.
            fun colorCenter(screen: Bitmap, matches: (Int) -> Boolean): PixelPoint? {
                var left = screen.width
                var top = screen.height
                var right = -1
                var bottom = -1
                var count = 0
                val row = IntArray(screen.width)
                for (y in 0 until screen.height) {
                    screen.getPixels(row, 0, screen.width, 0, y, screen.width, 1)
                    for (x in row.indices) if (matches(row[x])) {
                        left = minOf(left, x); right = maxOf(right, x)
                        top = minOf(top, y); bottom = maxOf(bottom, y); count++
                    }
                }
                val width = right - left + 1
                val height = bottom - top + 1
                if (count < 4 || width !in 2..20 || height !in 2..20 || count * 2 < width * height) return null
                return PixelPoint((left + right) / 2, (top + bottom) / 2)
            }
            fun screenshotPoints(): ImagePoints? {
                val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    check(screen.width == device.displayWidth && screen.height == device.displayHeight)
                    val blue = colorCenter(screen, ::isBlue) ?: return null
                    val red = colorCenter(screen, ::isRed) ?: return null
                    val target = colorCenter(screen, ::isMagenta) ?: return null
                    val firstAnchor = colorCenter(screen, ::isCyan) ?: return null
                    val secondAnchor = colorCenter(screen, ::isYellow) ?: return null
                    val dx = blue.x - target.x
                    val dy = red.y - target.y
                    if (dx !in 6..40 || dy !in 4..24 || dx <= dy ||
                        kotlin.math.abs(blue.y - target.y) > 1 || kotlin.math.abs(red.x - target.x) > 1) return null
                    val anchorDx = secondAnchor.x - firstAnchor.x
                    val anchorDy = secondAnchor.y - firstAnchor.y
                    if (anchorDx <= 0 || anchorDy <= 0 ||
                        kotlin.math.abs(anchorDx / 600.0 - anchorDy / 150.0) > .015 ||
                        kotlin.math.abs(firstAnchor.x + secondAnchor.x - 2 * target.x) > 2 ||
                        kotlin.math.abs(firstAnchor.y + secondAnchor.y - 2 * target.y) > 2) return null
                    return ImagePoints(blue, red, target, firstAnchor, secondAnchor)
                } finally { screen.recycle() }
            }
            var measured: ImagePoints? = null
            stage("actual-wide-photo-five-patches") { measured = screenshotPoints(); measured != null }
            val (blue, red, initialTarget, firstAnchor, secondAnchor) = requireNotNull(measured)
            // Lower-bound scale accounts for up to one screen pixel of rounding
            // at each anchor. Preserve the same dp layout while using more pixels.
            val scaleXLower = (secondAnchor.x - firstAnchor.x - 2).toDouble() / 600.0
            val scaleYLower = (secondAnchor.y - firstAnchor.y - 2).toDouble() / 150.0
            val width = 1200.0
            val height = 300.0
            val nominalX = 24.0 / width
            val nominalY = 11.0 / height
            check(scaleXLower > 0 && scaleYLower > 0)
            // Two pixels of relative uncertainty: one for marker and one
            // for target. Guarantee eligibility and opposing ranks before taps.
            val ex = 2.0 / (width * scaleXLower)
            val ey = 2.0 / (height * scaleYLower)
            fun square(value: Double) = value * value
            val scaleOk = scaleXLower >= .7 && scaleYLower >= .7
            val eligibleMargin = nominalX + ex < .05 && nominalY + ey < .05 && ex < nominalX && ey < nominalY
            val normalizedMargin = square(nominalX + ex) + square(ey) < square(nominalY - ey)
            val pixelMargin = square((nominalX - ex) * width) >
                square(ex * width) + square((nominalY + ey) * height)
            if (!scaleOk || !eligibleMargin || !normalizedMargin || !pixelMargin) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_WIDE_RANK_PREFLIGHT_FAILED scale=$scaleOk eligibility=$eligibleMargin normalized=$normalizedMargin pixel=$pixelMargin")
                error("Insufficient conservative synthetic rank margin")
            }
            fun countIs(value: Int): Boolean = vm.uiState.value.visibleCount == value
            check(device.click(blue.x, blue.y))
            await("first physical horizontal marker") { countIs(1) }
            compose.waitForIdle()
            check(device.click(red.x, red.y))
            await("second physical vertical marker") { countIs(2) }
            compose.waitForIdle()
            val both = vm.uiState.value
            check(both.detections.size == 2 && both.detections.all { it.isManualMarker && !it.isExcluded })
            val horizontal = both.detections[0]
            val vertical = both.detections[1]
            // The actual measured marker centers must be near their expected patches.
            val horizontalWithinRound = kotlin.math.abs(horizontal.centerX - (.5 + nominalX)) <= ex / 2 &&
                kotlin.math.abs(horizontal.centerY - .5) <= ey / 2
            val verticalWithinRound = kotlin.math.abs(vertical.centerX - .5) <= ex / 2 &&
                kotlin.math.abs(vertical.centerY - (.5 + nominalY)) <= ey / 2
            if (!horizontalWithinRound || !verticalWithinRound) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_WIDE_MARKER_ROUNDING_FAILED horizontal=$horizontalWithinRound vertical=$verticalWithinRound")
                error("Observed marker exceeds synthetic one-pixel bound")
            }
            check(kotlin.math.abs(horizontal.centerX - vertical.centerX) in .015f..0.05f &&
                kotlin.math.abs(horizontal.centerY - vertical.centerY) in .02f..0.05f)
            check(emptyInventory())
            marker("TWO_ADJACENT_ADDED")
            check(device.click(blue.x, blue.y))
            device.waitForIdle()
            delay(500)
            compose.waitForIdle()
            check(countIs(2) && vm.uiState.value.detections == both.detections && emptyInventory())
            marker("DUPLICATE_UNCHANGED")
            node(R.string.manual_marker_review).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review)
            node(R.string.manual_marker_add).assertIsNotSelected()
            marker("REVIEW_SELECTED_48DP")

            // The same real Activity and ViewModel remain after ordinary tab navigation.
            enabledControl(R.string.tab_history).assertIsNotSelected().performTouchInput { click(center) }
            enabledControl(R.string.tab_history).assertIsSelected()
            stage("actual-history-selected") { foreground() && visibleText(R.string.history_title) }
            enabledControl(R.string.tab_snap_verify).assertIsNotSelected().performTouchInput { click(center) }
            enabledControl(R.string.tab_snap_verify).assertIsSelected()
            check(foreground() && vm.uiState.value.generation == first.generation &&
                vm.uiState.value.capturedBitmap === first.capturedBitmap &&
                vm.uiState.value.detections == both.detections &&
                vm.uiState.value.manualMarkerMode == com.shelfpulse.ai.domain.model.ManualMarkerMode.REVIEW)
            selectedControl(R.string.manual_marker_review)
            node(R.string.manual_marker_add).assertIsNotSelected()
            marker("SAME_DRAFT_REVIEW_RETAINED")

            // The target itself can be tinted by a marker's translucent circle.
            // Two remote saturated anchors stay untouched. Only exact common
            // translation of both known image points is admitted; scaling/layout
            // that changes their displacement is a fixture failure, not a guess.
            fun translatedTarget(): PixelPoint? {
                val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    check(screen.width == device.displayWidth && screen.height == device.displayHeight)
                    val cyan = colorCenter(screen, ::isCyan) ?: return null
                    val yellow = colorCenter(screen, ::isYellow) ?: return null
                    val dx = cyan.x - firstAnchor.x
                    val dy = cyan.y - firstAnchor.y
                    if (yellow.x - secondAnchor.x != dx || yellow.y - secondAnchor.y != dy) return null
                    val target = PixelPoint(initialTarget.x + dx, initialTarget.y + dy)
                    if (target.x !in 0 until screen.width || target.y !in 0 until screen.height) return null
                    return target
                } finally { screen.recycle() }
            }
            suspend fun anchoredTarget(stageName: String): PixelPoint {
                var current: PixelPoint? = null
                stage(stageName) { current = translatedTarget(); current != null }
                return requireNotNull(current)
            }
            val reviewTarget = anchoredTarget("actual-review-remote-anchor-translation")
            // Independent distance check on actual marker centers and known target.
            // Allow one screen pixel of uncertainty on each axis, and demand
            // both eligibility and opposite ordering throughout the interval.
            // Use the conservative lower bounds measured before the original taps.
            fun distance(marker: com.shelfpulse.ai.domain.model.DetectionResult, x: Double, y: Double,
                         width: Double, height: Double): Double {
                val dx = (marker.centerX - x) * width
                val dy = (marker.centerY - y) * height
                return dx * dx + dy * dy
            }
            var allEligible = true
            var allNormalizedOpposite = true
            var allPixelOpposite = true
            for (x in listOf(.5 - ex / 2, .5 + ex / 2)) {
                for (y in listOf(.5 - ey / 2, .5 + ey / 2)) {
                    for (candidate in listOf(horizontal, vertical)) {
                        allEligible = allEligible && x >= candidate.x1 - .025f && x <= candidate.x2 + .025f &&
                            y >= candidate.y1 - .025f && y <= candidate.y2 + .025f
                    }
                    allNormalizedOpposite = allNormalizedOpposite &&
                        distance(horizontal, x, y, 1.0, 1.0) < distance(vertical, x, y, 1.0, 1.0)
                    allPixelOpposite = allPixelOpposite &&
                        distance(horizontal, x, y, width, height) > distance(vertical, x, y, width, height)
                }
            }
            if (!allEligible || !allNormalizedOpposite || !allPixelOpposite) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_WIDE_OBSERVED_RANK_FAILED eligibility=$allEligible normalized=$allNormalizedOpposite pixel=$allPixelOpposite")
                error("Observed synthetic ranks not robust at all corners")
            }
            check(device.click(reviewTarget.x, reviewTarget.y))
            await("pixel-nearest red marker excluded") {
                val current = vm.uiState.value.detections
                countIs(1) && current.map { it.id } == both.detections.map { it.id } &&
                    !current[0].isExcluded && current[1].isExcluded
            }
            compose.waitForIdle()
            val restoreTarget = anchoredTarget("actual-restore-remote-anchor-translation")
            check(device.click(restoreTarget.x, restoreTarget.y))
            await("pixel-nearest red marker restored") {
                countIs(2) && vm.uiState.value.detections == both.detections
            }
            compose.waitForIdle()
            check(emptyInventory())
            marker("REVIEW_EXCLUDED_RESTORED")
            marker("ASPECT_PIXEL_NEAREST_VERIFIED")
            val emptyTarget = anchoredTarget("actual-empty-review-remote-anchor-translation")
            val emptyX = emptyTarget.x + (blue.x - initialTarget.x) * 5
            val emptyScreen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                check(emptyX in 0 until emptyScreen.width)
                val pixel = emptyScreen.getPixel(emptyX, emptyTarget.y)
                check(Color.red(pixel) > 240 && Color.green(pixel) > 240 && Color.blue(pixel) > 240)
            } finally { emptyScreen.recycle() }
            check(device.click(emptyX, emptyTarget.y))
            device.waitForIdle()
            delay(500)
            compose.waitForIdle()
            check(countIs(2) && vm.uiState.value.detections.size == 2 && emptyInventory())
            marker("REVIEW_EMPTY_UNCHANGED")

            // Second independently generated photo. No row deletion or rewrite.
            val replacement = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
            Canvas(replacement).drawColor(Color.GREEN)
            val replacementPng = try {
                ByteArrayOutputStream().use { out ->
                    check(replacement.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray()
                }
            } finally { replacement.recycle() }
            createRow("replacement", replacementPng)
            openPicker()
            await("exactly two fixture thumbnails") { device.findObjects(thumbnail).size == 2 }
            val thumbnails = device.findObjects(thumbnail)
            check(thumbnails.size == 2)
            val pickerScreen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            val target = try {
                thumbnails.filter { item ->
                    val bounds = item.visibleBounds
                    if (bounds.width() < 20 || bounds.height() < 20) false else {
                        var green = 0
                        var total = 0
                        for (ix in 2..8) for (iy in 2..8) {
                            val x = bounds.left + bounds.width() * ix / 10
                            val y = bounds.top + bounds.height() * iy / 10
                            if (x in 0 until pickerScreen.width && y in 0 until pickerScreen.height) {
                                total++
                                if (isGreen(pickerScreen.getPixel(x, y))) green++
                            }
                        }
                        total == 49 && green >= 40
                    }
                }.singleOrNull()
            } finally { pickerScreen.recycle() }
            physicalThumbnail(requireNotNull(target) { "Unique green replacement thumbnail not established" })
            requireReview("replacement", first.generation, 400, 300)
            check(vm.uiState.value.capturedBitmap !== first.capturedBitmap)
            selectedControl(R.string.manual_marker_add)
            node(R.string.manual_marker_review).assertIsNotSelected()
            val last = vm.uiState.value
            check(last.visibleCount == 0 && last.detections.isEmpty() && last.isManualReview &&
                isGreen(requireNotNull(last.capturedBitmap).getPixel(200, 150)) && emptyInventory())
            check(last.telemetry.tileCount == 0 && last.telemetry.rawBoxCount == 0 &&
                last.telemetry.mergedBoxCount == 0 && last.telemetry.totalLatencyMs == 0f &&
                vm.pickerOutstanding.value == null && nativeUnmapped() && offline() &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            marker("REPLACEMENT_ADD_RESET_NO_SAVE")
        } finally {
            // The isolated emulator is discarded; do not delete a row unless
            // its ownership can be confirmed. No user files exist in fixture.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
