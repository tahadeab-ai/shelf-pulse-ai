package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Build
import android.view.View
import android.view.MotionEvent
import android.view.InputDevice
import android.os.SystemClock
import android.graphics.Rect
import androidx.compose.ui.semantics.SemanticsActions
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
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
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.NavigationTab
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual compact manual gestures on a real Activity-owned in-memory synthetic draft. */
@RunWith(AndroidJUnit4::class)
class ManualHeaderGestureRegressionFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    private enum class Phase { HOST, SEED_WINDOW, SEED_BITMAP, SEED_ADMISSION, GESTURES, MARKERS, COMPLETE }
    private enum class Kind { NONE, TIMEOUT, SECURITY, ASSERTION, ILLEGAL_STATE, ILLEGAL_ARGUMENT, OTHER }
    private fun kind(failure: Throwable): Kind = when (failure) {
        is kotlinx.coroutines.TimeoutCancellationException -> Kind.TIMEOUT
        is SecurityException -> Kind.SECURITY
        is AssertionError -> Kind.ASSERTION
        is IllegalStateException -> Kind.ILLEGAL_STATE
        is IllegalArgumentException -> Kind.ILLEGAL_ARGUMENT
        else -> Kind.OTHER
    }
    @Test fun adaptiveResetAcceptance() {
        try { runBlocking(Dispatchers.IO) { runRegression() } }
        catch (_: Throwable) { throw AssertionError("Synthetic gesture regression failed; see scalar evidence.") }
    }
    private suspend fun runRegression() {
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
        var activity: MainActivity? = null
        var phase = Phase.HOST
        var primaryFailed = false
        try {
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
            fun destination(label: String, stage: String): SemanticsNodeInteraction {
                compose.waitForIdle()
                val named = if (compact) hasContentDescription(label, substring = false)
                    else hasText(label, substring = false, ignoreCase = false)
                val matcher = named and hasClickAction() and isEnabled() and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
                check(compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1) {
                    "No unique enabled destination $stage"
                }
                return compose.onNode(matcher).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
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
                destination(englishHost.getString(R.string.tab_snap_verify), "EN_SNAP").assertIsSelected()
                val enHistoryLabel = englishHost.getString(R.string.tab_history)
                touchNav(destination(enHistoryLabel, "EN_HISTORY_BEFORE").assertIsNotSelected(), "EN_HISTORY")
                check(inspectResumedHost("en") === englishHost)
                val enTitle = heading(englishHost.getString(R.string.history_title), "EN_HISTORY")
                destination(enHistoryLabel, "EN_HISTORY_AFTER").assertIsSelected()
                val enLanguage = navControl("English", "EN_LANGUAGE")
                check(enTitle.fetchSemanticsNode().boundsInRoot.center.x < enLanguage.fetchSemanticsNode().boundsInRoot.center.x)
                touchNav(enLanguage, "EN_TO_AR")
                val host = requireHost("ar", "arabic-host")
                activity = host
                check(host !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
                val arTitle = heading(host.getString(R.string.history_title), "AR_HISTORY")
                destination(host.getString(R.string.tab_history), "AR_HISTORY_AFTER").assertIsSelected()
                val arLanguage = navControl("العربية", "AR_LANGUAGE")
                check(arTitle.fetchSemanticsNode().boundsInRoot.center.x > arLanguage.fetchSemanticsNode().boundsInRoot.center.x)
                val arSnapLabel = host.getString(R.string.tab_snap_verify)
                touchNav(destination(arSnapLabel, "AR_SNAP_BEFORE").assertIsNotSelected(), "AR_SNAP")
                check(inspectResumedHost("ar") === host)
                destination(arSnapLabel, "AR_SNAP_AFTER").assertIsSelected()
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
            destination(host.getString(R.string.tab_snap_verify), "INITIAL_SNAP").assertIsSelected()
            activity = host
            fun foreground(): Boolean = inspectResumedHost(language) === host
            fun safeWindow(): Boolean {
                if (!foreground() || !offline()) return false
                var safe = false
                instrumentation.runOnMainSync {
                    val focus = WindowInspector.getGlobalWindowViews().filter {
                        it.isAttachedToWindow && it.hasWindowFocus() && it.visibility == View.VISIBLE
                    }.singleOrNull()
                    safe = focus === host.window.decorView &&
                        focus?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false
                }
                return safe && compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
            }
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
            suspend fun stage(label: String, predicate: suspend () -> Boolean) = await(label, predicate)
            fun verifySyntheticBitmap(actual: Bitmap) {
                check(!actual.isRecycled && actual.width == 640 && actual.height == 640)
                // Bitmap may be hardware-backed. A bounded readback copy, if
                // required, does not alter the actual review bitmap or pixels.
                val readable = if (actual.config == Bitmap.Config.HARDWARE) {
                    requireNotNull(actual.copy(Bitmap.Config.ARGB_8888, false))
                } else actual
                try {
                    val magenta = listOf(
                        32 to 32, 608 to 32, 32 to 608, 608 to 608,
                        240 to 320, 400 to 320, 320 to 240, 320 to 400
                    )
                    val cyan = listOf(287, 320, 353).flatMap { x ->
                        listOf(287, 320, 353).map { y -> x to y }
                    }
                    fun matches(pixel: Int, expected: Int): Boolean =
                        Color.alpha(pixel) >= 250 &&
                            kotlin.math.abs(Color.red(pixel) - Color.red(expected)) <= 8 &&
                            kotlin.math.abs(Color.green(pixel) - Color.green(expected)) <= 8 &&
                            kotlin.math.abs(Color.blue(pixel) - Color.blue(expected)) <= 8
                    check(magenta.size + cyan.size == 17)
                    check(magenta.all { (x, y) -> matches(readable.getPixel(x, y), Color.MAGENTA) } &&
                        cyan.all { (x, y) -> matches(readable.getPixel(x, y), Color.CYAN) }) {
                        "Returned review bitmap does not match the owned synthetic fixture"
                    }
                } finally { if (readable !== actual) readable.recycle() }
            }
            // Direct synthetic seed for gesture regression only. This does
            // not invoke the Photo Picker, camera, any URI, or file provider.
            // Production manual capture admission accepts only the exact
            // current generation and an empty draft.
            fun sameLiveOwner(): Boolean {
                if (!foreground()) return false
                var same = false
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull()
                    same = resumed === host && !host.isDestroyed &&
                        host.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        ViewModelProvider(host)[SnapVerifyViewModel::class.java] === vm
                }
                return same && foreground()
            }
            phase = Phase.SEED_WINDOW
            await("owned active window before synthetic seed") { safeWindow() && sameLiveOwner() }
            check(emptyInventory() && nativeUnmapped() && offline() && vm.manualOnly &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled && vm.savingDrafts.value.isEmpty())
            val initialDraftState = vm.uiState.value
            check(initialDraftState.scanStatus == PhotoScanStatus.IDLE && initialDraftState.capturedBitmap == null &&
                initialDraftState.detections.isEmpty() && !initialDraftState.canCommitReview && vm.pickerOutstanding.value == null)
            phase = Phase.SEED_BITMAP
            val synthetic = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
            var accepted = false
            try {
                Canvas(synthetic).apply {
                    drawColor(Color.MAGENTA)
                    drawRect(272f, 272f, 368f, 368f, android.graphics.Paint().apply { color = Color.CYAN })
                }
                verifySyntheticBitmap(synthetic)
                phase = Phase.SEED_ADMISSION
                check(safeWindow() && sameLiveOwner() && offline() && emptyInventory())
                instrumentation.runOnMainSync {
                    // Reacquire the real Activity owner on Main, not a test
                    // ViewModel instance. Never replace a nonempty draft.
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull()
                    check(resumed === host && !host.isDestroyed && host.window.decorView.hasWindowFocus() &&
                        host.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        ViewModelProvider(host)[SnapVerifyViewModel::class.java] === vm)
                    val current = vm.uiState.value
                    check(vm.manualOnly && current.generation == initialDraftState.generation &&
                        current.scanStatus == PhotoScanStatus.IDLE && current.capturedBitmap == null &&
                        current.detections.isEmpty() && vm.pickerOutstanding.value == null &&
                        vm.savingDrafts.value.isEmpty() && !app.nativeEngine.modelReady.value &&
                        app.nativeEngine.detectorEpoch() == null)
                    val ticket = vm.captureTicket()
                    check(ticket == current.generation)
                    accepted = vm.processCapturedBitmap(synthetic, ticket)
                    check(accepted)
                    val admitted = vm.uiState.value
                    check(admitted.generation == initialDraftState.generation + 1 &&
                        admitted.capturedBitmap === synthetic && admitted.isManualReview &&
                        admitted.detections.isEmpty() && admitted.visibleCount == 0 &&
                        admitted.canCommitReview && vm.pickerOutstanding.value == null)
                }
            } finally {
                // Recycle only a rejected image never acquired by the real ViewModel.
                if (!accepted && vm.uiState.value.capturedBitmap !== synthetic && !synthetic.isRecycled) synthetic.recycle()
            }
            await("real manual review after direct seed") {
                safeWindow() && sameLiveOwner() && vm.uiState.value.isManualReview &&
                    vm.uiState.value.generation == initialDraftState.generation + 1 &&
                    vm.uiState.value.capturedBitmap === synthetic &&
                    vm.uiState.value.canCommitReview && vm.pickerOutstanding.value == null
            }
            val first = vm.uiState.value
            verifySyntheticBitmap(requireNotNull(first.capturedBitmap))
            check(first.visibleCount == 0 && first.detections.isEmpty() && !first.isSaved &&
                first.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty() && emptyInventory())
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_DIRECT_SEED $language $profile " +
                "liveOwner=true generationAdvanced=true points=17")

            phase = Phase.GESTURES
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
                verifySyntheticBitmap(requireNotNull(state.capturedBitmap))
                check(safeWindow() && sameLiveOwner() && state.generation == first.generation &&
                    state.capturedBitmap === first.capturedBitmap && state.detections == first.detections &&
                    state.visibleCount == 0 && state.manualMarkerMode == ManualMarkerMode.ADD &&
                    state.isManualReview && state.canCommitReview && vm.pickerOutstanding.value == null &&
                    !state.isSaved && state.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty() && emptyInventory() && nativeUnmapped() && offline())
                check(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
            }
            data class Region(val rect: Rect, val coverage: Float)
            data class Geometry(val offsetPx: Float, val image: Region?, val patch: Region?)
            // Read both color regions from ONE raster, with foreground and
            // semantic offset checks on both sides of screenshot acquisition.
            fun sampleGeometry(): Geometry? {
                check(safeWindow() && sameLiveOwner())
                val before = offset()
                val raw = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val screenshot = if (raw.config == Bitmap.Config.HARDWARE) {
                    requireNotNull(raw.copy(Bitmap.Config.ARGB_8888, false)).also { raw.recycle() }
                } else raw
                val regions = try {
                    check(screenshot.width == device.displayWidth && screenshot.height == device.displayHeight)
                    val pixels = IntArray(screenshot.width * screenshot.height)
                    screenshot.getPixels(pixels, 0, screenshot.width, 0, 0, screenshot.width, screenshot.height)
                    val left = IntArray(2) { screenshot.width }; val top = IntArray(2) { screenshot.height }
                    val right = IntArray(2) { -1 }; val bottom = IntArray(2) { -1 }; val counts = IntArray(2)
                    val colors = intArrayOf(Color.MAGENTA, Color.CYAN)
                    for (y in 0 until screenshot.height step 2) for (x in 0 until screenshot.width step 2) {
                        val pixel = pixels[y * screenshot.width + x]
                        for (i in colors.indices) {
                            if (kotlin.math.abs(Color.red(pixel) - Color.red(colors[i])) <= 4 &&
                                kotlin.math.abs(Color.green(pixel) - Color.green(colors[i])) <= 4 &&
                                kotlin.math.abs(Color.blue(pixel) - Color.blue(colors[i])) <= 4) {
                                left[i] = minOf(left[i], x); right[i] = maxOf(right[i], x)
                                top[i] = minOf(top[i], y); bottom[i] = maxOf(bottom[i], y); counts[i]++
                            }
                        }
                    }
                    Array<Region?>(2) { i ->
                        if (counts[i] < 200) null else {
                            val rect = Rect(left[i], top[i], right[i] + 2, bottom[i] + 2)
                            Region(rect, counts[i] * 4f / (rect.width() * rect.height()))
                        }
                    }
                } finally { screenshot.recycle() }
                check(safeWindow() && sameLiveOwner())
                val after = offset()
                if (kotlin.math.abs(after - before) > 1f) return null
                return Geometry(after, regions[0], regions[1])
            }
            fun nearRect(a: Rect?, b: Rect?, tolerance: Int): Boolean =
                if (a == null || b == null) a == null && b == null else
                    kotlin.math.abs(a.left - b.left) <= tolerance && kotlin.math.abs(a.top - b.top) <= tolerance &&
                    kotlin.math.abs(a.right - b.right) <= tolerance && kotlin.math.abs(a.bottom - b.bottom) <= tolerance
            fun equivalent(a: Geometry, b: Geometry): Boolean =
                kotlin.math.abs(a.offsetPx - b.offsetPx) <= 2f &&
                    nearRect(a.image?.rect, b.image?.rect, 4) && nearRect(a.patch?.rect, b.patch?.rect, 4)
            fun reportFrame(label: String, frame: Geometry?) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GEOMETRY_DIAGNOSTIC $language $profile stage=$label " +
                    "offsetPx=" + frame?.offsetPx + " image=" + frame?.image?.rect +
                    " imageCoverage=" + frame?.image?.coverage + " patch=" + frame?.patch?.rect +
                    " patchCoverage=" + frame?.patch?.coverage)
            }
            suspend fun settledGeometry(label: String, allowed: (Geometry) -> Boolean = { true }): Geometry {
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                var first: Geometry? = null
                var consecutive = 0
                var last: Geometry? = null
                while (SystemClock.elapsedRealtime() < deadline) {
                    val frame = sampleGeometry()
                    last = frame
                    if (frame != null && allowed(frame)) {
                        val prior = first
                        if (prior != null && equivalent(prior, frame)) consecutive++ else {
                            first = frame
                            consecutive = 1
                        }
                        if (consecutive == 3) return frame
                    } else {
                        first = null
                        consecutive = 0
                    }
                    // ScrollBy launches an animation asynchronously; three
                    // independent display frames must agree rather than trusting
                    // waitForIdle or a numerically restored scroll offset alone.
                    delay(150)
                }
                reportFrame(label, last)
                error("Stable same-frame geometry timed out: $label")
            }
            fun screenRect(control: SemanticsNodeInteraction): Rect {
                check(foreground())
                val bounds = control.fetchSemanticsNode().boundsInWindow
                val origin = IntArray(2)
                instrumentation.runOnMainSync {
                    val screen = IntArray(2)
                    val window = IntArray(2)
                    host.window.decorView.getLocationOnScreen(screen)
                    host.window.decorView.getLocationInWindow(window)
                    origin[0] = screen[0] - window[0]
                    origin[1] = screen[1] - window[1]
                }
                check(foreground())
                return Rect(
                    kotlin.math.floor(bounds.left + origin[0]).toInt(),
                    kotlin.math.floor(bounds.top + origin[1]).toInt(),
                    kotlin.math.ceil(bounds.right + origin[0]).toInt(),
                    kotlin.math.ceil(bounds.bottom + origin[1]).toInt()
                )
            }
            fun pageViewport(): Rect {
                check(compact)
                return screenRect(page()).also { r ->
                    check(r.width() > 0 && r.height() > 0 && r.left >= 0 && r.top >= 0 &&
                        r.right <= device.displayWidth && r.bottom <= device.displayHeight)
                }
            }
            fun resetControl(): SemanticsNodeInteraction {
                val named = hasText(host.getString(R.string.btn_reset_zoom), substring = false)
                val matcher = if (compact) named and hasAnyAncestor(pageScroll) and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)
                    else named and hasClickAction()
                check(compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1) { "Expected one actual reset control" }
                return compose.onNode(matcher)
            }
            fun requireScaleOneResetState() {
                check(foreground())
                if (compact) resetControl().assertIsNotEnabled()
                else check(!visibleText(R.string.btn_reset_zoom))
            }
            fun compactResetBounds(enabled: Boolean): Rect? {
                check(compact && foreground())
                val control = resetControl()
                if (enabled) control.assertIsEnabled().assertHasClickAction() else control.assertIsNotEnabled()
                val full = control.getUnclippedBoundsInRoot()
                val visible = control.fetchSemanticsNode().boundsInRoot
                val fullW = (full.right - full.left).value
                val fullH = (full.bottom - full.top).value
                check(fullW >= 48f && fullH >= 48f) { "Reset nominal target smaller than 48dp" }
                val requiredPx = 48f * density
                if (visible.width < requiredPx - .5f || visible.height < requiredPx - .5f ||
                    kotlin.math.abs(visible.width / density - fullW) > 1f ||
                    kotlin.math.abs(visible.height / density - fullH) > 1f) return null
                control.assertIsDisplayed()
                return screenRect(control).also { r ->
                    check(r.width() >= requiredPx - .5f && r.height() >= requiredPx - .5f &&
                        pageViewport().contains(r))
                }
            }
            fun adjacent(photo: Rect, button: Rect): Boolean =
                button.top >= photo.bottom && !Rect.intersects(photo, button)
            fun completeScaleOne(g: Geometry, requireCenteredPatch: Boolean): Boolean {
                val photo = g.image ?: return false
                val r = photo.rect
                // Preserve the prior minimum full-square criterion; smaller
                // normal viewports are logged and fail before any unsafe input.
                if (r.width() < 300 || r.height() < 300 || photo.coverage < .90f ||
                    kotlin.math.abs(r.width() - r.height()) > 8 ||
                    (compact && !pageViewport().contains(r))) return false
                if (!requireCenteredPatch) return true
                val patch = g.patch ?: return false
                return patch.coverage >= .90f && r.contains(patch.rect) &&
                    kotlin.math.abs(patch.rect.centerX() - r.centerX()) <= 4 &&
                    kotlin.math.abs(patch.rect.centerY() - r.centerY()) <= 4 &&
                    kotlin.math.abs(patch.rect.width() - r.width() * .15f) <= 4 &&
                    kotlin.math.abs(patch.rect.height() - r.height() * .15f) <= 4
            }
            suspend fun locateImage(label: String, requireCenteredPatch: Boolean = true,
                                    requireAdjacentReset: Boolean = false): Geometry {
                requireScaleOneResetState()
                if (!compact) return settledGeometry(label) { completeScaleOne(it, requireCenteredPatch) }
                var observed = settledGeometry("$label-initial")
                for (attempt in 0..32) {
                    val complete = completeScaleOne(observed, requireCenteredPatch)
                    if (complete) {
                        if (!requireAdjacentReset) return observed
                        val reset = compactResetBounds(false)
                        if (reset != null) {
                            val photo = requireNotNull(observed.image).rect
                            check(adjacent(photo, reset)) { "Reset overlaps owned photo: image=$photo reset=$reset" }
                            if (kotlin.math.abs(offset() - observed.offsetPx) <= 1f) return observed
                        }
                    }
                    val rect = observed.image?.rect
                    val viewport = pageViewport()
                    val before = observed.offsetPx
                    // Move in the owned page only. Coarse steps locate the photo;
                    // fine steps expose the persistent adjacent reset without
                    // using an image gesture or accepting a clipped control.
                    val step = (if (complete || rect != null) 48f else 96f) * density
                    setupScroll(if (rect != null && rect.top <= viewport.top + 2 && !complete) -step else step)
                    val next = settledGeometry("$label-scroll-$attempt")
                    if (kotlin.math.abs(next.offsetPx - before) <= 1f) {
                        reportFrame("$label-no-scroll-progress", next)
                        error("No scroll progress toward complete image and adjacent reset")
                    }
                    observed = next
                }
                reportFrame("$label-bounded-steps-exhausted", observed)
                error("Unable to locate complete stable synthetic image and adjacent reset")
            }
            val initial = locateImage("initial-complete-photo", requireAdjacentReset = compact)
            val image = requireNotNull(initial.image).rect
            val initialPatch = requireNotNull(initial.patch).rect
            val initialOffset = initial.offsetPx
            check(!compact || initialOffset >= 160f)
            requireScaleOneResetState()
            val originalReset = if (compact) requireNotNull(compactResetBounds(false)).also { reset ->
                check(adjacent(image, reset))
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_ADAPTIVE_RESET_DISABLED $language $profile image=$image reset=$reset")
            } else null
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_VIEWPORT_READY $language $profile offsetPx=$initialOffset image=$image patch=$initialPatch")
            suspend fun drag(x: Int, fromY: Int, toY: Int): Float {
                check(safeWindow() && sameLiveOwner() && x in 0 until device.displayWidth && fromY in 0 until device.displayHeight &&
                    toY in 0 until device.displayHeight && kotlin.math.abs(fromY - toY) >= 120)
                val before = offset()
                check(device.swipe(x, fromY, x, toY, 40))
                compose.waitForIdle()
                val after = settledGeometry("physical-drag")
                unchanged()
                return after.offsetPx - before
            }
            // Initial unzoomed image scroll already passed on this exact
            // source in both compact profiles; only the distinct remaining
            // pinch, zoomed pan, reset, post-reset scroll and marker gates follow.
            val x = image.centerX()
            // Physical horizontal pinch on the owned synthetic image. Use
            // explicit touch pointer IDs and cancel if an injected sequence fails.
            fun pinch() {
                val downTime = SystemClock.uptimeMillis()
                val props = Array(2) { index -> MotionEvent.PointerProperties().apply {
                    id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                var active = 0
                val startRadius = image.width() * .10f
                val endRadius = image.width() * .30f
                check(startRadius >= 30f && endRadius < image.width() / 2f)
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
                    event(MotionEvent.ACTION_DOWN, 1, startRadius); active = 1
                    event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, startRadius); active = 2
                    for (step in 1..14) event(MotionEvent.ACTION_MOVE, 2, startRadius + (endRadius - startRadius) * step / 14f)
                    event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, endRadius); active = 1
                    event(MotionEvent.ACTION_UP, 1, endRadius); active = 0
                } finally {
                    if (active > 0) runCatching { event(MotionEvent.ACTION_CANCEL, active, startRadius) }
                }
            }
            check(safeWindow() && sameLiveOwner())
            pinch()
            await("physical pinch enables real Reset Zoom") {
                foreground() && (if (compact) runCatching {
                    resetControl().assertIsEnabled(); true
                }.getOrDefault(false) else visibleText(R.string.btn_reset_zoom))
            }
            val zoomed = settledGeometry("pinch-rendered") { g ->
                val patch = g.patch
                kotlin.math.abs(g.offsetPx - initialOffset) <= 2f &&
                    patch != null && patch.coverage >= .90f &&
                    patch.rect.width() >= initialPatch.width() * 1.5f &&
                    patch.rect.height() >= initialPatch.height() * 1.5f
            }
            val zoomedPatch = requireNotNull(zoomed.patch).rect
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PINCH_ZOOMED $language $profile patch=$zoomedPatch")

            // The normal layout's overlay is unchanged by this product diff.
            // Only a focused exact-new-source actual pinch/reset smoke; its
            // previous complete pan/marker suite is historical evidence.
            if (!compact) {
                val oldReset = resetControl().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                val oldBounds = oldReset.fetchSemanticsNode().boundsInRoot
                check(oldBounds.width > 0f && oldBounds.height > 0f)
                oldReset.performTouchInput { click(center) }
                await("normal overlay removed after reset") { foreground() && !visibleText(R.string.btn_reset_zoom) }
                settledGeometry("normal-reset-rendered") { g ->
                    completeScaleOne(g, true) && nearRect(g.image?.rect, image, 4) &&
                        nearRect(g.patch?.rect, initialPatch, 4)
                }
                unchanged()
                check(emptyInventory() && nativeUnmapped() && offline() &&
                    !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                    app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                    !SyncPreferences(app).readState().config.enabled &&
                    vm.pickerOutstanding.value == null &&
                    kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_ADAPTIVE_RESET_NORMAL_SMOKE $language $profile")
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_NO_SAVE $language $profile")
                phase = Phase.COMPLETE
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PRIMARY $language $profile phase=$phase kind=NONE")
                return
            }

            // Expanded manual reset has a persistent outside-image slot. It
            // must be the same 48dp fully visible control in both states and
            // cannot cover the photograph or the physical pan path.
            val disabledReset = requireNotNull(originalReset)
            val enabledReset = requireNotNull(compactResetBounds(true))
            check(adjacent(image, enabledReset) && nearRect(enabledReset, disabledReset, 4))
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_ADAPTIVE_RESET_ENABLED $language $profile image=$image reset=$enabledReset")
            val clearance = 12
            val guardedReset = Rect(enabledReset).apply { inset(-clearance, -clearance) }
            val panHalf = 60
            val fromY = image.centerY() - panHalf
            val toY = image.centerY() + panHalf
            val predicted = Rect(zoomedPatch).apply { offset(0, panHalf * 2) }
            val swept = Rect(zoomedPatch.left, zoomedPatch.top, zoomedPatch.right, predicted.bottom)
            val safe = zoomedPatch.contains(x, fromY) &&
                image.contains(x, fromY) && image.contains(x, toY) &&
                swept.left >= image.left + clearance && swept.right <= image.right - clearance &&
                swept.top >= image.top + clearance && swept.bottom <= image.bottom - clearance &&
                !Rect.intersects(swept, guardedReset) &&
                !guardedReset.contains(x, fromY) && !guardedReset.contains(x, toY)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PAN_GEOMETRY $language $profile viewport=$image " +
                "reset=$enabledReset patch=$zoomedPatch swept=$swept clearancePx=$clearance safe=$safe")
            check(safe) { "Measured viewport cannot support fixed downward 120px pan" }
            val panDelta = drag(x, fromY, toY)
            check(kotlin.math.abs(panDelta) <= 2f)
            val panned = settledGeometry("zoomed-downward-pan-rendered") { g ->
                val patch = g.patch
                kotlin.math.abs(g.offsetPx - initialOffset) <= 2f &&
                    patch != null && patch.coverage >= .90f &&
                    patch.rect.centerY() >= zoomedPatch.centerY() + 30 &&
                    kotlin.math.abs(patch.rect.centerX() - zoomedPatch.centerX()) <= 4 &&
                    kotlin.math.abs(patch.rect.width() - zoomedPatch.width()) <= 4 &&
                    kotlin.math.abs(patch.rect.height() - zoomedPatch.height()) <= 4 &&
                    patch.rect.left >= image.left + clearance && patch.rect.right <= image.right - clearance &&
                    patch.rect.top >= image.top + clearance && patch.rect.bottom <= image.bottom - clearance &&
                    !Rect.intersects(patch.rect, guardedReset)
            }
            val pannedPatch = requireNotNull(panned.patch).rect
            check(nearRect(compactResetBounds(true), enabledReset, 4))
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_ZOOMED_PAN $language $profile pageDeltaPx=$panDelta patch=$pannedPatch")
            unchanged()

            resetControl().assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput { click(center) }
            await("actual reset disables adjacent control") {
                foreground() && runCatching { resetControl().assertIsNotEnabled(); true }.getOrDefault(false)
            }
            val resetFrame = settledGeometry("reset-rendered") { g ->
                completeScaleOne(g, true) && kotlin.math.abs(g.offsetPx - initialOffset) <= 2f &&
                    nearRect(g.image?.rect, image, 4) && nearRect(g.patch?.rect, initialPatch, 4)
            }
            val resetImage = requireNotNull(resetFrame.image).rect
            val resetAgain = requireNotNull(compactResetBounds(false))
            check(adjacent(resetImage, resetAgain) && nearRect(resetAgain, disabledReset, 4))
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_ADAPTIVE_RESET_RESTORED $language $profile image=$resetImage reset=$resetAgain")
            unchanged()
            val resetHalf = minOf(80, (resetImage.height() * .20f).toInt())
            check(resetHalf >= 60 && resetHalf < resetImage.height() / 2 && resetFrame.offsetPx >= 160f)
            val resetDrag = drag(resetImage.centerX(), resetImage.centerY() - resetHalf, resetImage.centerY() + resetHalf)
            check(resetDrag <= -40f)
            requireScaleOneResetState()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_RESET_SCROLL $language $profile deltaPx=$resetDrag")
            phase = Phase.MARKERS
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
                return sameLiveOwner() && !state.isSaved && state.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty() &&
                    state.generation == first.generation && state.capturedBitmap === first.capturedBitmap &&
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
            suspend fun tapCurrentCanvasCenter() {
                // At count two a real manual marker overlays the cyan patch.
                // Its full magenta square remains a coherent physical image
                // boundary; do not invent a patch center beneath the marker.
                val requireCenteredPatch = vm.uiState.value.detections.size < 2
                val frame = locateImage("current-canvas-center", requireCenteredPatch)
                val canvas = requireNotNull(frame.image).rect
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
            verifySyntheticBitmap(requireNotNull(vm.uiState.value.capturedBitmap))
            check(safeWindow() && sameLiveOwner() && !vm.uiState.value.isSaved &&
                vm.uiState.value.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty() &&
                vm.pickerOutstanding.value == null && emptyInventory() && nativeUnmapped() && offline() &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled)
            check(kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
            marker("NO_SAVE")
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_NO_SAVE $language $profile")
            phase = Phase.COMPLETE
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PRIMARY $language $profile phase=$phase kind=NONE")
        } catch (failure: Throwable) {
            primaryFailed = true
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_PRIMARY $language $profile phase=$phase kind=${kind(failure)}")
            throw AssertionError("Synthetic gesture primary failed")
        } finally {
            try {
                instrumentation.runOnMainSync { activity?.finish() }
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_CLEANUP $language $profile kind=NONE")
            } catch (failure: Throwable) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_GESTURE_CLEANUP $language $profile kind=${kind(failure)}")
                if (!primaryFailed) throw AssertionError("Synthetic gesture cleanup failed")
            }
        }
    }
}
