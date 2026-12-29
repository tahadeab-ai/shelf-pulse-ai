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
import android.graphics.Rect
import androidx.core.view.WindowCompat
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.getOrNull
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
import java.io.File

/** Actual navigation accessibility on a synthetic in-memory manual draft; no real picker or camera. */
@RunWith(AndroidJUnit4::class)
class DirectSeededNavigationFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    // Fixed sanitized phase/class and fixture stack frames only.
    private enum class FailureOrigin { PRIMARY, CLEANUP, SETUP }
    private enum class FailureKind { TIMEOUT, SECURITY, ASSERTION, ILLEGAL_STATE, ILLEGAL_ARGUMENT, OTHER }
    private enum class FailurePhase {
        SETUP, HOST_AND_APPEARANCE, SEED_WINDOW, SEED_BITMAP, SEED_ADMISSION,
        NAVIGATION_ROUTES, VISUAL_CAPTURE, COMPLETE, FINISH_ACTIVITY, CLEANUP_FINAL
    }
    private data class FailureSnapshot(
        val origin: FailureOrigin, val phase: FailurePhase, val kind: FailureKind,
        val frames: List<StackTraceElement>
    )

    private fun snapshot(origin: FailureOrigin, phase: FailurePhase, failure: Throwable): FailureSnapshot {
        val kind = when (failure) {
            is kotlinx.coroutines.TimeoutCancellationException -> FailureKind.TIMEOUT
            is SecurityException -> FailureKind.SECURITY
            is AssertionError -> FailureKind.ASSERTION
            is IllegalStateException -> FailureKind.ILLEGAL_STATE
            is IllegalArgumentException -> FailureKind.ILLEGAL_ARGUMENT
            else -> FailureKind.OTHER
        }
        val frames = failure.stackTrace.asSequence().filter { frame ->
            frame.className.startsWith("com.shelfpulse.ai.DirectSeededNavigationFixtureTest") &&
                frame.className.matches(Regex("[A-Za-z0-9_.$]+")) &&
                frame.methodName.matches(Regex("[A-Za-z0-9_.$<>-]+")) &&
                frame.fileName == "DirectSeededNavigationFixtureTest.kt" && frame.lineNumber in 1..10_000
        }.take(24).map { frame ->
            StackTraceElement(frame.className, frame.methodName, "DirectSeededNavigationFixtureTest.kt", frame.lineNumber)
        }.toList()
        return FailureSnapshot(origin, phase, kind, frames)
    }

    // Never attach the original throwable, its raw message, cause or
    // suppressed exceptions to the runner-visible exception.
    private class SanitizedDiagnosticFailure(val evidence: FailureSnapshot) : AssertionError(
        when (evidence.origin) {
            FailureOrigin.PRIMARY -> "Navigation diagnostic primary failed; see scalar markers."
            FailureOrigin.CLEANUP -> "Navigation diagnostic cleanup failed; see scalar markers."
            FailureOrigin.SETUP -> "Navigation diagnostic setup failed."
        }
    ) {
        init { stackTrace = evidence.frames.toTypedArray() }
    }

    @Test fun proveSeededNavigation() {
        try { runBlocking(Dispatchers.IO) { runSeededNavigationProof() } }
        catch (failure: Throwable) {
            // Recreate even our own exception at the public runner boundary;
            // coroutine or library machinery cannot carry raw attached causes.
            val evidence = if (failure is SanitizedDiagnosticFailure) failure.evidence
                else snapshot(FailureOrigin.SETUP, FailurePhase.SETUP, failure)
            throw SanitizedDiagnosticFailure(evidence)
        }
    }

    private suspend fun runSeededNavigationProof() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "en" || language == "ar")
        val profile = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureProfile"))
        check(profile == "compact" || profile == "normal")
        val theme = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureTheme"))
        check(theme == "light" || theme == "dark")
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
        var phase = FailurePhase.HOST_AND_APPEARANCE
        var primaryFailure: FailureSnapshot? = null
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

            // Actual theme preference through the real History appearance control;
            // the fixed image viewport and unrelated legacy dialogs remain dark.
            // The adjacent Reset control inherits the selected shell Material3 theme.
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
                touchNav(destination(history, "APPEARANCE_HISTORY_BEFORE").assertIsNotSelected(), "APPEARANCE_HISTORY")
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
                touchNav(destination(snap, "APPEARANCE_SNAP_BEFORE").assertIsNotSelected(), "APPEARANCE_SNAP")
                destination(snap, "APPEARANCE_SNAP_AFTER").assertIsSelected()
                check(inspectResumedHost(language) === host)
            }
            val expectedNight = if (theme == "dark") android.content.res.Configuration.UI_MODE_NIGHT_YES
                else android.content.res.Configuration.UI_MODE_NIGHT_NO
            check((host.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == expectedNight)
            await("actual selected shell appearance") { selectedThemeReady() }
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_THEME_VERIFIED $language $theme")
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
                if (!foreground() || !offline() || !selectedThemeReady()) return false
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
            fun nativeUnmapped() = java.io.File("/proc/self/maps").useLines { lines ->
                lines.none { it.contains("lib_shelfpulse_native.so") }
            }
            check(java.io.File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
            check(nativeUnmapped())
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
            // Direct synthetic seed for navigation testing only. This does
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
            phase = FailurePhase.SEED_WINDOW
            await("owned active window before synthetic seed") { safeWindow() && sameLiveOwner() }
            check(emptyInventory() && nativeUnmapped() && offline() && vm.manualOnly &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null &&
                app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                !SyncPreferences(app).readState().config.enabled && vm.savingDrafts.value.isEmpty())
            val initial = vm.uiState.value
            check(initial.scanStatus == PhotoScanStatus.IDLE && initial.capturedBitmap == null &&
                initial.detections.isEmpty() && !initial.canCommitReview && vm.pickerOutstanding.value == null)
            phase = FailurePhase.SEED_BITMAP
            val synthetic = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
            var accepted = false
            try {
                Canvas(synthetic).apply {
                    drawColor(Color.MAGENTA)
                    drawRect(272f, 272f, 368f, 368f, android.graphics.Paint().apply { color = Color.CYAN })
                }
                verifySyntheticBitmap(synthetic)
                phase = FailurePhase.SEED_ADMISSION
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
                    check(vm.manualOnly && current.generation == initial.generation &&
                        current.scanStatus == PhotoScanStatus.IDLE && current.capturedBitmap == null &&
                        current.detections.isEmpty() && vm.pickerOutstanding.value == null &&
                        vm.savingDrafts.value.isEmpty() && !app.nativeEngine.modelReady.value &&
                        app.nativeEngine.detectorEpoch() == null)
                    val ticket = vm.captureTicket()
                    check(ticket == current.generation)
                    accepted = vm.processCapturedBitmap(synthetic, ticket)
                    check(accepted)
                    val admitted = vm.uiState.value
                    check(admitted.generation == initial.generation + 1 &&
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
                    vm.uiState.value.generation == initial.generation + 1 &&
                    vm.uiState.value.capturedBitmap === synthetic &&
                    vm.uiState.value.canCommitReview && vm.pickerOutstanding.value == null
            }
            val first = vm.uiState.value
            verifySyntheticBitmap(requireNotNull(first.capturedBitmap))
            check(first.visibleCount == 0 && first.detections.isEmpty() && !first.isSaved &&
                first.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty() && emptyInventory())
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_DIRECT_SEED $language $profile $theme " +
                "liveOwner=true generationAdvanced=true points=17")

            // These are actual selectable destination nodes, not mock buttons.
            // Compact visual text is intentionally absent from accessibility
            // semantics; the full original localized names must remain.
            fun screenRect(control: SemanticsNodeInteraction): Rect {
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
                return Rect(
                    kotlin.math.floor(bounds.left + origin[0]).toInt(),
                    kotlin.math.floor(bounds.top + origin[1]).toInt(),
                    kotlin.math.ceil(bounds.right + origin[0]).toInt(),
                    kotlin.math.ceil(bounds.bottom + origin[1]).toInt()
                )
            }
            fun control(tab: NavigationTab) = destination(host.getString(tab.titleRes), tab.name)
            fun checkTabs(selected: NavigationTab): Map<NavigationTab, Rect> {
                check(safeWindow())
                compose.waitForIdle()
                val controls = NavigationTab.values().associateWith { tab ->
                    val target = control(tab)
                    if (selected == tab) target.assertIsSelected() else target.assertIsNotSelected()
                    val config = target.fetchSemanticsNode().config
                    val fullTitle = host.getString(tab.titleRes)
                    if (compact) {
                        check(config.getOrNull(SemanticsProperties.ContentDescription) == listOf(fullTitle)) {
                            "Missing or duplicate compact destination announcement: ${tab.name}"
                        }
                        check(config.getOrNull(SemanticsProperties.Text).isNullOrEmpty()) {
                            "Compact visual text leaked as duplicate spoken label: ${tab.name}"
                        }
                    } else {
                        target.assertTextEquals(fullTitle)
                    }
                    val full = target.getUnclippedBoundsInRoot()
                    val visible = target.fetchSemanticsNode().boundsInRoot
                    val fullW = (full.right - full.left).value
                    val fullH = (full.bottom - full.top).value
                    val requiredPx = 48f * density
                    check(fullW >= 48f && fullH >= 48f &&
                        visible.width >= requiredPx && visible.height >= requiredPx &&
                        kotlin.math.abs(visible.width / density - fullW) <= 1f &&
                        kotlin.math.abs(visible.height / density - fullH) <= 1f) {
                        "Clipped or undersized destination: ${tab.name}"
                    }
                    screenRect(target).also { r ->
                        check(r.left >= 0 && r.top >= 0 && r.right <= device.displayWidth &&
                            r.bottom <= device.displayHeight && r.width() >= requiredPx &&
                            r.height() >= requiredPx)
                    }
                }
                val rects = controls.values.toList()
                check(rects.indices.all { i -> (i + 1 until rects.size).all { j ->
                    !Rect.intersects(rects[i], rects[j])
                } })
                check(rects.map { it.centerY() }.distinct().size == 1)
                val xs = rects.map { it.centerX() }
                check(if (language == "ar") xs.zipWithNext().all { (a, b) -> a > b }
                    else xs.zipWithNext().all { (a, b) -> a < b })
                check(safeWindow())
                return controls
            }
            suspend fun unchanged() {
                check(sameLiveOwner())
                val state = vm.uiState.value
                verifySyntheticBitmap(requireNotNull(state.capturedBitmap))
                check(state.generation == first.generation &&
                    state.capturedBitmap === first.capturedBitmap &&
                    state.scanStatus == PhotoScanStatus.MANUAL_REVIEW &&
                    state.detections == first.detections && state.visibleCount == 0 &&
                    state.canCommitReview && !state.isSaved && state.lastSavedSessionId == null &&
                    vm.pickerOutstanding.value == null && vm.savingDrafts.value.isEmpty() &&
                    emptyInventory() && nativeUnmapped() && !app.nativeEngine.modelReady.value &&
                    app.nativeEngine.detectorEpoch() == null && offline() &&
                    app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                    !SyncPreferences(app).readState().config.enabled)
            }
            suspend fun checkRoute(tab: NavigationTab) {
                await("actual destination ${tab.name}") {
                    safeWindow() && when (tab) {
                        NavigationTab.SNAP_VERIFY -> visibleText(R.string.manual_photo_title) &&
                            vm.uiState.value.isManualReview && (!compact || runCatching {
                                val review = hasTestTag("manual_review_scroll") and hasScrollAction()
                                check(compose.onAllNodes(review).fetchSemanticsNodes().size == 1)
                                compose.onNode(review).assertIsDisplayed()
                                true
                            }.getOrDefault(false))
                        NavigationTab.HISTORY -> visibleText(R.string.history_title)
                        NavigationTab.LIVE_SCAN, NavigationTab.VIDEO_AUDIT ->
                            visibleText(R.string.manual_model_unavailable)
                    }
                }
                checkTabs(tab)
                unchanged()
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_SELECTED $language $profile $theme ${tab.name}")
            }
            phase = FailurePhase.NAVIGATION_ROUTES
            await("owned active review window") { safeWindow() }
            checkRoute(NavigationTab.SNAP_VERIFY)
            var selected = NavigationTab.SNAP_VERIFY
            for (next in listOf(NavigationTab.LIVE_SCAN, NavigationTab.VIDEO_AUDIT,
                NavigationTab.HISTORY, NavigationTab.SNAP_VERIFY)) {
                val expected = checkTabs(selected).getValue(next)
                val target = control(next).assertIsNotSelected()
                check(safeWindow() && screenRect(target) == expected)
                // Physical touch, not a direct ViewModel assignment or semantics click.
                target.performTouchInput { click(center) }
                compose.waitForIdle()
                checkRoute(next)
                selected = next
            }
            unchanged()
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_DRAFT_RETAINED $language $profile $theme")

            phase = FailurePhase.VISUAL_CAPTURE
            // Artifact comes only from this real app-owned synthetic seeded
            // review. Neither a mock view nor a later screenshot substitutes
            // for the measured state. Label fit still needs visual inspection.
            data class ActiveWindowProof(val id: Int, val bounds: Rect)
            fun captureWindowProof(): ActiveWindowProof? {
                if (!safeWindow() || !sameLiveOwner()) return null
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
                return try {
                    val r = Rect()
                    root.getBoundsInScreen(r)
                    if (root.packageName?.toString() != app.packageName || !root.isVisibleToUser ||
                        root.windowId < 0 || r.width() <= 0 || r.height() <= 0 ||
                        r.left < 0 || r.top < 0 || r.right > device.displayWidth ||
                        r.bottom > device.displayHeight) null
                    else ActiveWindowProof(root.windowId, r)
                } finally { root.recycle() }
            }
            await("own focused review with hidden IME before exact capture") { captureWindowProof() != null }
            compose.waitForIdle()
            instrumentation.waitForIdleSync()
            device.waitForIdle()
            unchanged()
            // Header measurement only; do not click the language switcher
            // while the real Activity owns a retained synthetic draft.
            // Baseline is a diagnostic, never labeled corrected/accepted.
            val headerExpectation = requireNotNull(
                InstrumentationRegistry.getArguments().getString("fixtureHeaderExpectation")
            )
            check(headerExpectation == "baseline" || headerExpectation == "stacked")
            data class HeaderNode(
                val count: Int, val visible: Rect?, val fullWidthDp: Float?, val fullHeightDp: Float?,
                val displayed: Boolean
            )
            fun headerNode(matcher: SemanticsMatcher, unmerged: Boolean): HeaderNode {
                val nodes = compose.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes()
                if (nodes.size != 1) return HeaderNode(nodes.size, null, null, null, false)
                val target = compose.onNode(matcher, useUnmergedTree = unmerged)
                val full = target.getUnclippedBoundsInRoot()
                return HeaderNode(
                    1, screenRect(target), (full.right - full.left).value,
                    (full.bottom - full.top).value, runCatching { target.assertIsDisplayed(); true }.getOrDefault(false)
                )
            }
            val titleMatcher = hasText(host.getString(R.string.manual_photo_title), substring = false, ignoreCase = false)
            val descriptionMatcher = hasText(host.getString(R.string.manual_photo_instructions), substring = false, ignoreCase = false)
            val chipMatcher = hasText(if (language == "ar") "العربية" else "English",
                substring = false, ignoreCase = false) and hasClickAction() and isEnabled()
            fun headerSnapshot(): List<HeaderNode> = listOf(
                headerNode(titleMatcher, true), headerNode(chipMatcher, false),
                headerNode(descriptionMatcher, true)
            )
            fun reportHeader(nodes: List<HeaderNode>, window: Rect) {
                val names = listOf("TITLE", "LANGUAGE", "DESCRIPTION")
                for ((index, node) in nodes.withIndex()) {
                    val visible = node.visible
                    val status = when {
                        node.count == 0 -> "MISSING"
                        node.count != 1 -> "DUPLICATE"
                        visible == null || !node.displayed || visible.width() <= 0 || visible.height() <= 0 ||
                            !window.contains(visible) || node.fullWidthDp == null || node.fullHeightDp == null ||
                            kotlin.math.abs(visible.width() / density - node.fullWidthDp) > 1f ||
                            kotlin.math.abs(visible.height() / density - node.fullHeightDp) > 1f -> "CLIPPED"
                        else -> "FULL"
                    }
                    val width = if (visible != null) visible.width().coerceAtLeast(0) else 0
                    val height = if (visible != null) visible.height().coerceAtLeast(0) else 0
                    val left = visible?.left ?: -1
                    val top = visible?.top ?: -1
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_HEADER_NODE $language $profile $theme " +
                        "${names[index]} status=$status leftPx=$left topPx=$top widthPx=$width heightPx=$height")
                }
            }
            fun assertStackedHeader(nodes: List<HeaderNode>, window: Rect) {
                val rects = nodes.map { node ->
                    val rect = requireNotNull(node.visible)
                    check(node.count == 1 && node.displayed && rect.width() > 0 && rect.height() > 0 &&
                        window.contains(rect) && node.fullWidthDp != null && node.fullHeightDp != null &&
                        kotlin.math.abs(rect.width() / density - node.fullWidthDp) <= 1f &&
                        kotlin.math.abs(rect.height() / density - node.fullHeightDp) <= 1f)
                    rect
                }
                check(nodes[1].fullWidthDp!! >= 48f && nodes[1].fullHeightDp!! >= 48f &&
                    rects[1].width() >= density * 48f && rects[1].height() >= density * 48f)
                check(rects.zipWithNext().all { (above, below) ->
                    (below.top - above.bottom) / density in 0f..16f && !Rect.intersects(above, below)
                })
                val title = rects[0]
                val chip = rects[1]
                check(if (language == "ar") kotlin.math.abs(title.right - chip.right) <= density
                    else kotlin.math.abs(title.left - chip.left) <= density)
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_HEADER_STACKED_PASS $language $profile $theme")
            }
            val windowBefore = requireNotNull(captureWindowProof())
            val before = checkTabs(NavigationTab.SNAP_VERIFY)
            check(before.values.all { windowBefore.bounds.contains(it) } &&
                captureWindowProof() == windowBefore)
            val headerBefore = headerSnapshot()
            reportHeader(headerBefore, windowBefore.bounds)
            if (compact && headerExpectation == "stacked") assertStackedHeader(headerBefore, windowBefore.bounds)
            check(captureWindowProof() == windowBefore)
            val shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                check(!shot.isRecycled && shot.width == expectedWidth * 2 &&
                    shot.height == expectedHeight * 2)
                val after = checkTabs(NavigationTab.SNAP_VERIFY)
                val windowAfter = requireNotNull(captureWindowProof())
                check(before == after && windowBefore == windowAfter &&
                    after.values.all { windowAfter.bounds.contains(it) })
                check(headerSnapshot() == headerBefore)
                unchanged()
                check(captureWindowProof() == windowBefore &&
                    kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
                val gallery = File(app.filesDir, "direct-seeded-navigation-gallery")
                check(gallery.mkdir() && gallery.isDirectory && gallery.list().orEmpty().isEmpty())
                val name = "$language-$profile-$theme-navigation.png"
                val file = File(gallery, name)
                check(!file.exists())
                java.io.FileOutputStream(file).use { out ->
                    check(shot.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
                check(file.isFile && file.length() in 24..4_000_000 &&
                    gallery.list().orEmpty().toSet() == setOf(name))
                unchanged()
                check(captureWindowProof() == windowBefore &&
                    checkTabs(NavigationTab.SNAP_VERIFY) == before)
                after.forEach { (tab, rect) ->
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_SEEDED_RECT $language $profile $theme ${tab.name} $rect")
                }
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CAPTURE_WINDOW $language $profile $theme id=${windowBefore.id} ${windowBefore.bounds}")
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CAPTURE $language $profile $theme")
            } finally { shot.recycle() }
            unchanged()
            check(safeWindow() && kotlin.math.abs(host.resources.configuration.fontScale - expectedFont) < .001f)
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_NO_SAVE $language $profile $theme")
            phase = FailurePhase.COMPLETE
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_PRIMARY $language $profile $theme phase=$phase kind=NONE")
        } catch (failure: Throwable) {
            val evidence = snapshot(FailureOrigin.PRIMARY, phase, failure)
            primaryFailure = evidence
            // Only the fixed phase/class are emitted; retain safe original
            // fixture frames locally for the sanitized runner boundary.
            try {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_PRIMARY $language $profile $theme phase=${evidence.phase} kind=${evidence.kind}")
            } catch (_: Throwable) { /* Never mask the primary classification. */ }
        } finally {
            // No external media exists to clean up. The only fixture PNG is local for
            // the exact controlled artifact transfer after success. The disposable
            // Activity owns its accepted in-memory draft.
            var cleanupFailure: FailureSnapshot? = null
            try { instrumentation.runOnMainSync { activity?.finish() } }
            catch (failure: Throwable) {
                cleanupFailure = snapshot(FailureOrigin.CLEANUP, FailurePhase.FINISH_ACTIVITY, failure)
            }
            val primary = primaryFailure
            try {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_FINAL $language $profile $theme " +
                    "primary=${primary?.kind?.name ?: "NONE"} " +
                    "cleanup=${cleanupFailure?.kind?.name ?: "NONE"} " +
                    "cleanupPhase=${cleanupFailure?.phase?.name ?: "NONE"}")
            } catch (failure: Throwable) {
                if (cleanupFailure == null) cleanupFailure = snapshot(FailureOrigin.CLEANUP, FailurePhase.CLEANUP_FINAL, failure)
            }
            val failure = primary ?: cleanupFailure
            if (failure != null) throw SanitizedDiagnosticFailure(failure)
        }
    }
}
