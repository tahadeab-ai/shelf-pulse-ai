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
        check(language == "ar")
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
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(145f, 50f, 154f, 200f, Paint().apply { color = Color.BLUE })
            drawRect(158f, 50f, 167f, 200f, Paint().apply { color = Color.RED })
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
            // The previous shell-only Arabic setup left the resumed Activity English.
            // Establish English first, then exercise the real localized History control.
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
            requireReview("first", initialGeneration, 320, 240)
            val first = vm.uiState.value
            check(first.capturedBitmap?.width == 320 && first.capturedBitmap?.height == 240 &&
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
            data class PairPixels(val blueX: Int, val redX: Int, val y: Int)
            fun isBlue(pixel: Int) = Color.blue(pixel) > 220 && Color.red(pixel) < 35 && Color.green(pixel) < 35
            fun isRed(pixel: Int) = Color.red(pixel) > 220 && Color.green(pixel) < 35 && Color.blue(pixel) < 35
            fun isGreen(pixel: Int) = Color.green(pixel) > 220 && Color.red(pixel) < 35 && Color.blue(pixel) < 35
            fun pairedPixels(): PairPixels? {
                val screen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    check(screen.width == device.displayWidth && screen.height == device.displayHeight)
                    val pixels = IntArray(screen.width * screen.height)
                    screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
                    val matches = mutableListOf<PairPixels>()
                    for (y in 0 until screen.height) {
                        val blue = (0 until screen.width).filter { isBlue(pixels[y * screen.width + it]) }
                        val red = (0 until screen.width).filter { isRed(pixels[y * screen.width + it]) }
                        if (blue.size < 4 || red.size < 4) continue
                        if (blue.last() - blue.first() + 1 != blue.size || red.last() - red.first() + 1 != red.size) continue
                        val bx = (blue.first() + blue.last()) / 2
                        val rx = (red.first() + red.last()) / 2
                        if (rx > bx && rx - bx <= 40 && kotlin.math.abs(blue.size - red.size) <= 4) {
                            matches += PairPixels(bx, rx, y)
                        }
                    }
                    if (matches.size < 20) return null
                    val center = matches[matches.size / 2]
                    if (matches.count { kotlin.math.abs(it.blueX - center.blueX) <= 1 &&
                            kotlin.math.abs(it.redX - center.redX) <= 1 } < matches.size * .9) return null
                    return center
                } finally { screen.recycle() }
            }
            var measured: PairPixels? = null
            await("actual synthetic adjacent blue/red image centers") { measured = pairedPixels(); measured != null }
            val points = requireNotNull(measured)
            fun countIs(value: Int): Boolean = vm.uiState.value.visibleCount == value
            check(device.click(points.blueX, points.y))
            await("first physical marker") { countIs(1) }
            compose.waitForIdle()
            check(device.click(points.redX, points.y))
            await("second adjacent physical marker") { countIs(2) }
            compose.waitForIdle()
            val both = vm.uiState.value
            check(both.detections.size == 2 && both.detections.all { it.isManualMarker && !it.isExcluded })
            check(kotlin.math.abs(both.detections[1].centerX - both.detections[0].centerX) in .025f..0.05f)
            check(emptyInventory())
            marker("TWO_ADJACENT_ADDED")
            check(device.click(points.blueX, points.y))
            device.waitForIdle()
            delay(500)
            compose.waitForIdle()
            check(countIs(2) && vm.uiState.value.detections == both.detections && emptyInventory())
            marker("DUPLICATE_UNCHANGED")
            node(R.string.manual_marker_review).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review)
            node(R.string.manual_marker_add).assertIsNotSelected()
            marker("REVIEW_SELECTED_48DP")
            check(device.click(points.blueX, points.y))
            await("review excluded exact earlier marker") {
                countIs(1) && vm.uiState.value.detections[0].isExcluded && !vm.uiState.value.detections[1].isExcluded
            }
            compose.waitForIdle()
            check(device.click(points.blueX, points.y))
            await("review restored exact earlier marker") { countIs(2) && vm.uiState.value.detections.none { it.isExcluded } }
            compose.waitForIdle()
            check(emptyInventory())
            marker("REVIEW_EXCLUDED_RESTORED")
            val emptyX = points.blueX + (points.redX - points.blueX) * 5
            val emptyScreen = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                check(emptyX in 0 until emptyScreen.width)
                val pixel = emptyScreen.getPixel(emptyX, points.y)
                check(Color.red(pixel) > 240 && Color.green(pixel) > 240 && Color.blue(pixel) > 240)
            } finally { emptyScreen.recycle() }
            check(device.click(emptyX, points.y))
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
