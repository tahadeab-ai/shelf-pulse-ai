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
import android.view.View
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.provider.MediaStore
import android.util.Log
import androidx.core.view.WindowCompat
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
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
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
import java.io.File
import java.util.regex.Pattern

/** Exact merged-source UI gallery: synthetic photo, physical controls and Compose text-input events. No signed APK, physical handset, system keyboard, detector or TalkBack certification. */
@RunWith(AndroidJUnit4::class)
class ManualMarkerControlsGalleryFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun captureMarkerControlsGallery(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en" || language == "ar")
        val theme = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureTheme"))
        check(theme == "light" || theme == "dark")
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
        // Deliberately geometric, owned synthetic fixture; no stock/store/photo data.
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(230, 234, 241))
            drawRect(250f, 160f, 390f, 320f, Paint().apply { color = Color.rgb(70, 118, 178) })
            drawRect(0f, 340f, 120f, 480f, Paint().apply { color = Color.rgb(178, 124, 60) })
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
            check(createdRows.isEmpty())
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

            // Actual theme preference through the real History appearance control;
            // the fixed image viewport and unrelated legacy dialogs remain dark.
            // MarkerControlsDialog inherits the selected shell Material3 theme.
            val desiredTheme = if (theme == "light") ShelfPulseThemeMode.LIGHT else ShelfPulseThemeMode.DARK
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
            if (theme == "light") {
                val history = host.getString(R.string.tab_history)
                touchNav(navControl(history, "APPEARANCE_HISTORY_BEFORE").assertIsNotSelected(), "APPEARANCE_HISTORY")
                check(inspectResumedHost(language) === host)
                heading(host.getString(R.string.history_title), "APPEARANCE_HISTORY")
                val listMatcher = hasScrollAction() and hasScrollToIndexAction()
                check(compose.onAllNodes(listMatcher).fetchSemanticsNodes().size == 1)
                val appearance = hasText(host.getString(R.string.appearance_title), substring = false) and
                    hasClickAction() and isEnabled()
                compose.onNode(listMatcher).performScrollToNode(appearance)
                val appearanceControl = compose.onNode(appearance).assertIsDisplayed().assertIsEnabled()
                touchNav(appearanceControl, "APPEARANCE_OPEN")
                val lightOption = compose.onNode(hasText(host.getString(R.string.appearance_light), substring = false) and
                    hasClickAction() and hasAnyAncestor(isDialog()))
                lightOption.performScrollTo().assertIsDisplayed().assertIsEnabled().assertIsNotSelected()
                touchNav(lightOption, "APPEARANCE_LIGHT")
                await("actual selected light shell") { selectedThemeReady() }
                lightOption.assertIsSelected()
                val close = compose.onNode(hasText(host.getString(R.string.btn_close), substring = false) and
                    hasClickAction() and hasAnyAncestor(isDialog()))
                touchNav(close.assertIsDisplayed().assertIsEnabled(), "APPEARANCE_CLOSE")
                await("appearance modal dismissed") { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
                val snap = host.getString(R.string.tab_snap_verify)
                touchNav(navControl(snap, "APPEARANCE_SNAP_BEFORE").assertIsNotSelected(), "APPEARANCE_SNAP")
                navControl(snap, "APPEARANCE_SNAP_AFTER").assertIsSelected()
                check(inspectResumedHost(language) === host)
            }
            val expectedNight = if (theme == "dark") android.content.res.Configuration.UI_MODE_NIGHT_YES
                else android.content.res.Configuration.UI_MODE_NIGHT_NO
            check((host.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == expectedNight)
            await("actual selected shell appearance") { selectedThemeReady() }
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GALLERY_THEME_VERIFIED $language $theme")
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
            fun marker(key: String) { Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GALLERY_" + key + " " + language + " " + theme) }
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
            requireReview("first", initialGeneration, 640, 480)
            val first = vm.uiState.value
            check(first.capturedBitmap?.width == 640 && first.capturedBitmap?.height == 480 &&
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


            val gallery = File(app.filesDir, "marker-controls-gallery")
            check(gallery.mkdir() && gallery.isDirectory && gallery.list().orEmpty().isEmpty())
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
                await("exact own focused dialog root insets") { imeVisible() != null }
                if (imeVisible() == true) {
                    // Test-only capture preparation: hide the system IME through
                    // the actual focused own window; do not change app callbacks.
                    instrumentation.runOnMainSync {
                        val root = requireNotNull(focusedRoot())
                        requireNotNull(root.windowInsetsController).hide(WindowInsets.Type.ime())
                    }
                }
                await("IME hidden while dialog remains") { imeVisible() == false && dialogVisible() }
            }
            suspend fun capture(name: String, checkSurface: () -> Unit) {
                check(name in setOf("modes", "add-dialog", "review-dialog"))
                await("own foreground and keyboard hidden $name") { foreground() && offline() && imeVisible() == false }
                compose.waitForIdle()
                instrumentation.waitForIdleSync()
                device.waitForIdle()
                delay(350)
                check(foreground() && offline() && selectedThemeReady() && imeVisible() == false)
                checkSurface()
                check(emptyInventory() && nativeUnmapped() && !app.nativeEngine.modelReady.value)
                val target = File(gallery, "$language-$theme-$name.png")
                check(!target.exists())
                val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    check(screenshot.width == 960 && screenshot.height == 1920)
                    java.io.FileOutputStream(target).use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { screenshot.recycle() }
                check(target.isFile && target.length() in 1..4_000_000)
                Log.i("ShelfPulseMarkerQA", "MARKER_CONTROLS_GALLERY_CAPTURE $language-$theme-$name")
            }
            val edgeX = if (language == "ar") "٠" else "0"
            val edgeY = if (language == "ar") "۱۰۰۰۰" else "10000"
            openControls()
            enter(R.string.manual_marker_x, edgeX)
            enter(R.string.manual_marker_y, edgeY)
            hideDialogIme()
            capture("add-dialog") {
                check(dialogVisible() && sameDraft(emptyList(), ManualMarkerMode.ADD))
                field(R.string.manual_marker_x).assertIsDisplayed()
                field(R.string.manual_marker_y).assertIsDisplayed()
                check(field(R.string.manual_marker_x).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == edgeX &&
                    field(R.string.manual_marker_y).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == edgeY)
                require48(dialogControl(host.getString(R.string.manual_marker_add_point)))
            }
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("edge count staged") { countIs(1) && vm.uiState.value.detections.size == 1 }
            val edgeDraft = vm.uiState.value.detections.toList()
            val edge = edgeDraft.single()
            check(edge.isManualMarker && !edge.isExcluded &&
                edge.x1 == 0f && edge.x2 == .025f && edge.y1 == .975f && edge.y2 == 1f &&
                sameDraft(edgeDraft, ManualMarkerMode.ADD))
            enter(R.string.manual_marker_x, if (language == "ar") "٥٠٠٠" else "5000")
            enter(R.string.manual_marker_y, if (language == "ar") "۵۰۰۰" else "5000")
            clickDialog(host.getString(R.string.manual_marker_add_point))
            await("two marker draft staged") { countIs(2) && vm.uiState.value.detections.size == 2 }
            val both = vm.uiState.value.detections.toList()
            check(both[0] == edge && both[1].id != edge.id && markerAt(both[1], .5f, .5f) &&
                sameDraft(both, ManualMarkerMode.ADD) && emptyInventory())
            closeControls()
            await("keyboard hidden on marker shell") { imeVisible() == false && foreground() }

            enabledControl(R.string.manual_marker_review).performTouchInput { click(center) }
            selectedControl(R.string.manual_marker_review)
            capture("modes") {
                check(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    sameDraft(both, ManualMarkerMode.REVIEW))
                selectedControl(R.string.manual_marker_review)
                node(R.string.manual_marker_add).assertIsNotSelected().assertIsDisplayed()
                require48(enabledControl(R.string.manual_marker_controls))
            }

            openControls()
            val pointPrefix = if (language == "ar") "النقطة:" else "Point:"
            val edgeLabel = host.getString(R.string.manual_marker_center, 0, 10000)
            val interiorLabel = host.getString(R.string.manual_marker_center, 5000, 5000)
            check(edgeLabel.startsWith(pointPrefix) && interiorLabel.startsWith(pointPrefix) &&
                edgeLabel != host.getString(R.string.manual_marker_center, 125, 9875))
            val listMatcher = hasScrollAction() and hasScrollToIndexAction() and hasAnyAncestor(isDialog())
            check(compose.onAllNodes(listMatcher).fetchSemanticsNodes().size == 1)
            fun pointMatcher(label: String) = hasText(label, substring = false) and hasAnyAncestor(isDialog())
            val reviewList = compose.onNode(listMatcher)
            reviewList.performScrollToNode(pointMatcher(interiorLabel))
            compose.onNode(pointMatcher(interiorLabel)).assertIsDisplayed()
            reviewList.performScrollToNode(pointMatcher(edgeLabel))
            val edgeAction = dialogControl(host.getString(R.string.manual_marker_exclude_number, 1))
            // The edge row and its exact identity action must both be visible before capture.
            capture("review-dialog") {
                check(dialogVisible() && sameDraft(both, ManualMarkerMode.REVIEW))
                compose.onNode(pointMatcher(edgeLabel)).assertIsDisplayed()
                require48(edgeAction)
            }
            closeControls()
            check(sameDraft(both, ManualMarkerMode.REVIEW) && vm.pickerOutstanding.value == null &&
                emptyInventory() && nativeUnmapped() && offline() &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled)
            check(gallery.list().orEmpty().toSet() == setOf(
                "$language-$theme-add-dialog.png", "$language-$theme-modes.png", "$language-$theme-review-dialog.png"))
            marker("NO_SAVE")
        } finally {
            // The runner is disposable and owns only synthetic inputs.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
