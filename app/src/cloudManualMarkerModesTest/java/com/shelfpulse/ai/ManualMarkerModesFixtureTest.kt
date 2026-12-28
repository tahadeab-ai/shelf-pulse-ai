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
import android.os.SystemClock
import android.view.KeyEvent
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

/** Fresh offline API35 emulator: real picker, real dialog actions and Compose text-input events. No system IME or TalkBack certification. */
@RunWith(AndroidJUnit4::class)
class ManualMarkerModesFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun coordinateDialogAndReviewModes(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en" || language == "ar")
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
        // Synthetic fixture only: distinct from the green replacement photo.
        val bitmap = Bitmap.createBitmap(1200, 300, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.WHITE) }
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
            fun require48(control: SemanticsNodeInteraction) {
                control.assertIsDisplayed().assertIsEnabled()
                val bounds = control.getUnclippedBoundsInRoot()
                check(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
            }
            fun clickDialog(label: String) {
                val control = dialogControl(label)
                require48(control)
                // Actual pointer event, not a callback invocation.
                control.performTouchInput { click(center) }
                compose.waitForIdle()
            }
            suspend fun openControls() {
                stage("marker-controls-ready") { foreground() && controlDisplayed(R.string.manual_marker_controls) }
                require48(enabledControl(R.string.manual_marker_controls))
                enabledControl(R.string.manual_marker_controls).performTouchInput { click(center) }
                stage("marker-dialog-visible") { dialogVisible() }
                require48(dialogControl(host.getString(R.string.manual_marker_close)))
            }
            fun field(label: Int): SemanticsNodeInteraction {
                val text = host.getString(label)
                val matcher = hasSetTextAction() and hasAnyAncestor(isDialog()) and
                    (hasText(text, substring = false) or hasAnyDescendant(hasText(text, substring = false)))
                return compose.onNode(matcher)
            }
            fun enter(label: Int, value: String) {
                val control = field(label)
                control.performScrollTo()
                require48(control)
                control.performTouchInput { click(center) }
                control.assertIsFocused()
                control.performTextClearance()
                control.performTextInput(value)
                compose.waitForIdle()
                check(control.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == value)
            }
            fun assertFeedback(label: Int) {
                val feedback = compose.onNode(hasText(host.getString(label), substring = false) and hasAnyAncestor(isDialog()))
                if (label == R.string.manual_marker_coordinate_invalid) feedback.performScrollTo()
                feedback.assertIsDisplayed()
            }
            suspend fun closeControls() {
                clickDialog(host.getString(R.string.manual_marker_close))
                stage("dialog-closed") { foreground() && !dialogVisible() }
            }
            fun markerAt(marker: DetectionResult, x: Float, y: Float): Boolean =
                marker.isManualMarker && !marker.isExcluded &&
                    kotlin.math.abs(marker.centerX - x) < .00001f &&
                    kotlin.math.abs(marker.centerY - y) < .00001f
            fun countIs(n: Int): Boolean = vm.uiState.value.visibleCount == n

            openControls()
            enter(R.string.manual_marker_x, "10001")
            enter(R.string.manual_marker_y, "5000")
            assertFeedback(R.string.manual_marker_coordinate_invalid)
            dialogControl(host.getString(R.string.manual_marker_add_point)).assertIsNotEnabled()
            check(sameDraft(emptyList(), ManualMarkerMode.ADD) && emptyInventory())
            marker("INVALID_COORDINATE_REJECTED")
            // Inject real editable-text events into the focused production fields.
            // This proves supported Unicode text handling, not a specific OS IME.
            enter(R.string.manual_marker_x, if (language == "ar") "٥٠٠٠" else "5000")
            enter(R.string.manual_marker_y, if (language == "ar") "۵۰۰۰" else "5000")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("first coordinate accepted") { countIs(1) && vm.uiState.value.detections.size == 1 }
            val one = vm.uiState.value.detections.toList()
            check(one.size == 1 && markerAt(one.single(), .5f, .5f) &&
                sameDraft(one, ManualMarkerMode.ADD) && emptyInventory())
            assertFeedback(R.string.manual_marker_added)
            marker("FIRST_COORDINATE_ADDED")
            enter(R.string.manual_marker_x, if (language == "ar") "۵۴۰۰" else "5400")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("second coordinate accepted") { countIs(2) && vm.uiState.value.detections.size == 2 }
            val both = vm.uiState.value.detections.toList()
            check(both[0] == one.single() && markerAt(both[1], .54f, .5f) &&
                both[0].id != both[1].id && sameDraft(both, ManualMarkerMode.ADD) && emptyInventory())
            marker("ADJACENT_COORDINATES_ADDED")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            assertFeedback(R.string.manual_marker_coordinate_duplicate)
            check(sameDraft(both, ManualMarkerMode.ADD) && emptyInventory())
            marker("DUPLICATE_UNCHANGED")
            closeControls()

            enabledControl(R.string.manual_marker_review).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review)
            check(sameDraft(both, ManualMarkerMode.REVIEW))
            openControls()
            // List Review is explicitly identity-based: marker 1 only.
            val excludeFirst = host.getString(R.string.manual_marker_exclude_number, 1)
            val restoreFirst = host.getString(R.string.manual_marker_restore_number, 1)
            clickDialog(excludeFirst)
            val excluded = listOf(both[0].copy(isExcluded = true), both[1])
            await("first exact marker excluded") { sameDraft(excluded, ManualMarkerMode.REVIEW) }
            check(emptyInventory())
            clickDialog(restoreFirst)
            await("first exact marker restored") { sameDraft(both, ManualMarkerMode.REVIEW) }
            assertFeedback(R.string.manual_marker_restored)
            check(emptyInventory())
            marker("REVIEW_IDENTITY_RESTORED")
            // Actual Back key pair to the resumed own dialog, not the UiDevice
            // accessibility-event wait boolean. The observed UI transition is the gate.
            check(foreground() && dialogVisible())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            stage("review-back-dismiss") { foreground() && !dialogVisible() &&
                controlDisplayed(R.string.manual_marker_review) }
            selectedControl(R.string.manual_marker_review)
            check(sameDraft(both, ManualMarkerMode.REVIEW) && emptyInventory())
            marker("REVIEW_BACK_DISMISSED")

            // Cancel the actual system picker, preserving the current draft/mode.
            openPicker()
            stage("cancel-exact-fixture-picker") { device.findObjects(thumbnail).size == 1 &&
                device.currentPackageName != app.packageName && vm.pickerOutstanding.value != null }
            val pickerPackage = device.currentPackageName
            check(!pickerPackage.isNullOrEmpty() && pickerPackage != app.packageName &&
                device.findObjects(thumbnail).size == 1 && device.currentPackageName == pickerPackage)
            // External system picker is not an instrumentation-owned window.
            // Inject exactly one physical Back key pair through UiAutomation.
            // Injection booleans are diagnostics; actual cancellation is a state/UI gate.
            val downTime = SystemClock.uptimeMillis()
            val down = instrumentation.uiAutomation.injectInputEvent(
                KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
            val up = instrumentation.uiAutomation.injectInputEvent(
                KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_PICKER_BACK_DELIVERY down=$down up=$up")
            stage("picker-cancel-return") { foreground() && vm.pickerOutstanding.value == null &&
                controlDisplayed(R.string.manual_marker_review) }
            check(sameDraft(both, ManualMarkerMode.REVIEW) && emptyInventory())
            selectedControl(R.string.manual_marker_review)
            marker("PICKER_CANCEL_PRESERVED")

            // Explicit edge regression after every prior control/Back/cancel check.
            // Do not use the production inverse helper as the expected-coordinate oracle.
            enabledControl(R.string.manual_marker_add).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_add)
            check(sameDraft(both, ManualMarkerMode.ADD) && emptyInventory())
            openControls()
            enter(R.string.manual_marker_x, if (language == "ar") "٠" else "0")
            enter(R.string.manual_marker_y, if (language == "ar") "۱۰۰۰۰" else "10000")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("first boundary corner accepted") { countIs(3) && vm.uiState.value.detections.size == 3 }
            val firstCornerDraft = vm.uiState.value.detections.toList()
            val firstCorner = firstCornerDraft[2]
            check(firstCornerDraft.take(2) == both && firstCorner.isManualMarker && !firstCorner.isExcluded &&
                firstCorner.id !in both.map { it.id } &&
                firstCorner.x1 == 0f && firstCorner.x2 == .025f &&
                firstCorner.y1 == .975f && firstCorner.y2 == 1f &&
                firstCorner.centerX > 0f && firstCorner.centerY < 1f &&
                sameDraft(firstCornerDraft, ManualMarkerMode.ADD) && emptyInventory())
            clickDialog(host.getString(R.string.manual_marker_add_point))
            assertFeedback(R.string.manual_marker_coordinate_duplicate)
            check(sameDraft(firstCornerDraft, ManualMarkerMode.ADD) && emptyInventory())
            enter(R.string.manual_marker_x, if (language == "ar") "١٠٠٠٠" else "10000")
            enter(R.string.manual_marker_y, if (language == "ar") "۰" else "0")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("opposite-axis corner accepted") { countIs(4) && vm.uiState.value.detections.size == 4 }
            val edgeDraft = vm.uiState.value.detections.toList()
            val secondCorner = edgeDraft[3]
            check(edgeDraft.take(3) == firstCornerDraft && secondCorner.isManualMarker && !secondCorner.isExcluded &&
                secondCorner.id !in firstCornerDraft.map { it.id } &&
                secondCorner.x1 == .975f && secondCorner.x2 == 1f &&
                secondCorner.y1 == 0f && secondCorner.y2 == .025f &&
                secondCorner.centerX < 1f && secondCorner.centerY > 0f &&
                sameDraft(edgeDraft, ManualMarkerMode.ADD) && emptyInventory())
            clickDialog(host.getString(R.string.manual_marker_add_point))
            assertFeedback(R.string.manual_marker_coordinate_duplicate)
            check(sameDraft(edgeDraft, ManualMarkerMode.ADD) && emptyInventory())
            marker("EDGE_ENTRY_CLIPPED_EXACT")
            closeControls()

            enabledControl(R.string.manual_marker_review).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review)
            check(sameDraft(edgeDraft, ManualMarkerMode.REVIEW))
            openControls()
            // The only index-scrollable node inside the real Review dialog is the
            // four-row LazyColumn. Scroll just to exact localized text/button targets,
            // never guessed positions or mutable VM actions.
            fun scrollReview(label: String, clickable: Boolean = false): SemanticsNodeInteraction {
                check(foreground() && dialogVisible())
                val listMatcher = hasScrollAction() and hasScrollToIndexAction() and hasAnyAncestor(isDialog())
                check(compose.onAllNodes(listMatcher).fetchSemanticsNodes().size == 1)
                val textMatcher = hasText(label, substring = false) and hasAnyAncestor(isDialog())
                val wanted = if (clickable) textMatcher and hasClickAction() else textMatcher
                val list = compose.onNode(listMatcher)
                list.performScrollToNode(wanted)
                compose.waitForIdle()
                check(compose.onAllNodes(wanted).fetchSemanticsNodes().size == 1)
                return compose.onNode(wanted).assertIsDisplayed()
            }
            val firstPointLabel = host.getString(R.string.manual_marker_center, 0, 10000)
            val secondPointLabel = host.getString(R.string.manual_marker_center, 10000, 0)
            val pointPrefix = if (language == "ar") "النقطة:" else "Point:"
            check(firstPointLabel.startsWith(pointPrefix) && secondPointLabel.startsWith(pointPrefix) &&
                firstPointLabel != secondPointLabel &&
                firstPointLabel != host.getString(R.string.manual_marker_center, 125, 9875) &&
                secondPointLabel != host.getString(R.string.manual_marker_center, 9875, 125))
            scrollReview(firstPointLabel)
            scrollReview(secondPointLabel)
            val excludeCorner = host.getString(R.string.manual_marker_exclude_number, 3)
            val restoreCorner = host.getString(R.string.manual_marker_restore_number, 3)
            scrollReview(excludeCorner, clickable = true)
            clickDialog(excludeCorner)
            val cornerExcluded = edgeDraft.toMutableList().also { it[2] = firstCorner.copy(isExcluded = true) }
            await("exact first corner excluded") { sameDraft(cornerExcluded, ManualMarkerMode.REVIEW) }
            check(emptyInventory())
            scrollReview(firstPointLabel)
            scrollReview(restoreCorner, clickable = true)
            clickDialog(restoreCorner)
            await("same exact corner restored") { sameDraft(edgeDraft, ManualMarkerMode.REVIEW) }
            check(emptyInventory())
            scrollReview(firstPointLabel)
            scrollReview(secondPointLabel)
            closeControls()
            check(sameDraft(edgeDraft, ManualMarkerMode.REVIEW) && emptyInventory())
            selectedControl(R.string.manual_marker_review)
            marker("EDGE_REVIEW_LABELS_EXACT")
            fun isGreen(pixel: Int) = Color.green(pixel) > 220 && Color.red(pixel) < 35 && Color.blue(pixel) < 35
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
