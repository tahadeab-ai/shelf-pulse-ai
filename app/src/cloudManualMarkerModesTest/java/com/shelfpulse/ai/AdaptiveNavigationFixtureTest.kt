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
import androidx.core.view.WindowCompat
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import java.io.File
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.provider.MediaStore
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
import androidx.test.uiautomator.UiObject2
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
import java.io.ByteArrayOutputStream

/** Actual navigation accessibility, physical tab selection and retained synthetic photo review. */
@RunWith(AndroidJUnit4::class)
class AdaptiveNavigationFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    // Diagnostic-only classifications. Never emit actual media names, owner
    // package values, URI, query error messages, or external content.
    private enum class QueryState { OK, NULL_CURSOR, SECURITY_ERROR, QUERY_ERROR }
    private enum class RowCount { ZERO, ONE, MULTIPLE, UNKNOWN }
    private enum class Match { MATCH, NULL, MISMATCH, UNKNOWN }
    private data class RowProbe(
        val query: QueryState, val rows: RowCount, val owner: Match, val name: Match
    ) {
        val exact: Boolean
            get() = query == QueryState.OK && rows == RowCount.ONE &&
                owner == Match.MATCH && name == Match.MATCH
    }

    private enum class FailureOrigin { PRIMARY, CLEANUP, SETUP }
    private enum class FailureKind { TIMEOUT, SECURITY, ASSERTION, ILLEGAL_STATE, ILLEGAL_ARGUMENT, OTHER }
    private enum class FailurePhase {
        SETUP, CREATE_SYNTHETIC_ROW, HOST_AND_APPEARANCE, IMPORT_CONTROL, PICKER_FOREGROUND,
        SINGLE_PROVIDER_THUMBNAIL, PICKER_ROW_BEFORE_TAP, PICKER_PHYSICAL_TAP, FIRST_RETURN_HOST,
        FIRST_REVIEW_STATE, FIRST_BITMAP_GENERATION, FIRST_MANUAL_COMMIT_ELIGIBLE,
        RETURNED_BITMAP_PROBES, RETURNED_OWNED_ROW, NAVIGATION_ROUTES, LOCAL_CAPTURE, COMPLETE,
        UNEXPECTED_STAGE, CLEANUP_ROWS, BEFORE_FINISH, FINISH_ACTIVITY, AFTER_FINISH,
        SETTLE_WAIT, AFTER_SETTLE, BEFORE_DELETE, CLEANUP_FINAL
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
            frame.className.startsWith("com.shelfpulse.ai.AdaptiveNavigationFixtureTest") &&
                frame.className.matches(Regex("[A-Za-z0-9_.$]+")) &&
                frame.methodName.matches(Regex("[A-Za-z0-9_.$<>-]+")) &&
                frame.fileName == "AdaptiveNavigationFixtureTest.kt" && frame.lineNumber in 1..10_000
        }.take(24).map { frame ->
            StackTraceElement(frame.className, frame.methodName, "AdaptiveNavigationFixtureTest.kt", frame.lineNumber)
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

    @Test fun diagnoseNavigationCleanup() {
        try { runBlocking(Dispatchers.IO) { runNavigationCleanupDiagnostic() } }
        catch (failure: Throwable) {
            // Recreate even our own exception at the public runner boundary;
            // coroutine or library machinery cannot carry raw attached causes.
            val evidence = if (failure is SanitizedDiagnosticFailure) failure.evidence
                else snapshot(FailureOrigin.SETUP, FailurePhase.SETUP, failure)
            throw SanitizedDiagnosticFailure(evidence)
        }
    }

    private suspend fun runNavigationCleanupDiagnostic() {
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
        var phase = FailurePhase.CREATE_SYNTHETIC_ROW
        var primaryFailure: FailureSnapshot? = null
        fun probeOwnedRow(row: Pair<android.net.Uri, String>): RowProbe {
            fun unknown(query: QueryState) = RowProbe(query, RowCount.UNKNOWN, Match.UNKNOWN, Match.UNKNOWN)
            fun match(actual: String?, expected: String): Match = when (actual) {
                null -> Match.NULL
                expected -> Match.MATCH
                else -> Match.MISMATCH
            }
            return try {
                val cursor = resolver.query(row.first, arrayOf(
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DISPLAY_NAME),
                    null, null, null) ?: return unknown(QueryState.NULL_CURSOR)
                cursor.use {
                    if (!it.moveToFirst()) RowProbe(QueryState.OK, RowCount.ZERO, Match.UNKNOWN, Match.UNKNOWN)
                    else {
                        val owner = match(if (it.isNull(0)) null else it.getString(0), app.packageName)
                        val name = match(if (it.isNull(1)) null else it.getString(1), row.second)
                        val count = if (it.moveToNext()) RowCount.MULTIPLE else RowCount.ONE
                        RowProbe(QueryState.OK, count, owner, name)
                    }
                }
            } catch (_: SecurityException) { unknown(QueryState.SECURITY_ERROR) }
            catch (_: Exception) { unknown(QueryState.QUERY_ERROR) }
        }
        fun reportProbe(stage: String, row: Pair<android.net.Uri, String>): RowProbe =
            probeOwnedRow(row).also { observed ->
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_ROW_PROBE $language $profile $theme " +
                    "stage=$stage query=${observed.query} rows=${observed.rows} " +
                    "owner=${observed.owner} name=${observed.name} exact=${observed.exact}")
            }
        fun assertOwnedRow(row: Pair<android.net.Uri, String>, stage: String) {
            check(reportProbe(stage, row).exact) { "Exact owned synthetic row not established at $stage" }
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
            assertOwnedRow(row, "CREATE_PENDING")
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            assertOwnedRow(row, "CREATE_PUBLISHED")
            return row
        }
        try {
            // First fixture-owned, independently generated valid photo.
            createRow("valid", png)
            phase = FailurePhase.HOST_AND_APPEARANCE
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
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            await("actual localized camera optional message") { visibleText(R.string.manual_camera_optional) }
            enabledControl(R.string.manual_enable_camera).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            check(device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            check(device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            fun marker(key: String) { Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_" + key + " $language $profile $theme") }
            fun nativeUnmapped() = java.io.File("/proc/self/maps").useLines { lines ->
                lines.none { it.contains("lib_shelfpulse_native.so") }
            }
            check(java.io.File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
            check(nativeUnmapped())
            // Only the approved system Photo Picker variant for this API-35
            // disposable Google/AOSP image. Package, thumbnail namespace and
            // foreground must agree; never click a generic non-app window.
            val approvedPickerPackages = setOf(
                "com.android.providers.media.module",
                "com.google.android.providers.media.module"
            )
            fun approvedPicker(): String? {
                val pkg = device.currentPackageName ?: return null
                if (pkg !in approvedPickerPackages) return null
                // UiDevice reports the most recent accessibility package;
                // bind that report to the actual current active window too.
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
                return try {
                    pkg.takeIf { root.packageName?.toString() == it && root.isVisibleToUser }
                } finally { root.recycle() }
            }
            fun ownedPickerThumbnail(): Pair<String, UiObject2>? {
                val pkg = approvedPicker() ?: return null
                if (!offline() || vm.pickerOutstanding.value == null) return null
                val matches = device.findObjects(By.res(pkg, "icon_thumbnail").pkg(pkg))
                val target = matches.singleOrNull() ?: return null
                if (device.currentPackageName != pkg || target.applicationPackage != pkg ||
                    target.resourceName != "$pkg:id/icon_thumbnail") return null
                return pkg to target
            }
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
                phase = when (label) {
                    "import-control" -> FailurePhase.IMPORT_CONTROL
                    "picker-foreground" -> FailurePhase.PICKER_FOREGROUND
                    "single-provider-thumbnail" -> FailurePhase.SINGLE_PROVIDER_THUMBNAIL
                    "first-return-host" -> FailurePhase.FIRST_RETURN_HOST
                    "first-review-state" -> FailurePhase.FIRST_REVIEW_STATE
                    "first-bitmap-generation" -> FailurePhase.FIRST_BITMAP_GENERATION
                    "first-manual-commit-eligible" -> FailurePhase.FIRST_MANUAL_COMMIT_ELIGIBLE
                    else -> FailurePhase.UNEXPECTED_STAGE
                }
                check(phase != FailurePhase.UNEXPECTED_STAGE)
                try { await(label, predicate) }
                catch (failure: AssertionError) { diagnostic(label); throw failure }
            }
            suspend fun openPicker() {
                stage("import-control") { foreground() && controlDisplayed(R.string.btn_import_photo) }
                enabledControl(R.string.btn_import_photo).performTouchInput { click(center) }
                stage("picker-foreground") { approvedPicker() != null && offline() &&
                    vm.pickerOutstanding.value != null }
            }
            fun physicalOwnedThumbnail(): String {
                // Recheck the exact fixture-owned MediaStore item and reacquire
                // a single fresh provider thumbnail immediately before the tap.
                phase = FailurePhase.PICKER_ROW_BEFORE_TAP
                assertOwnedRow(createdRows.single(), "BEFORE_PICKER_TAP")
                phase = FailurePhase.PICKER_PHYSICAL_TAP
                val (pkg, target) = requireNotNull(ownedPickerThumbnail())
                val bounds = target.visibleBounds
                check(bounds.width() > 0 && bounds.height() > 0 && bounds.left >= 0 &&
                    bounds.top >= 0 && bounds.right <= device.displayWidth &&
                    bounds.bottom <= device.displayHeight)
                check(offline() && vm.pickerOutstanding.value != null &&
                    target.applicationPackage == pkg &&
                    target.resourceName == "$pkg:id/icon_thumbnail" && approvedPicker() == pkg)
                check(device.click(bounds.centerX(), bounds.centerY()))
                return pkg
            }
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
            stage("single-provider-thumbnail") { ownedPickerThumbnail() != null }
            val pickerPackage = physicalOwnedThumbnail()
            requireReview("first", initialGeneration, 640, 640)
            val first = vm.uiState.value
            phase = FailurePhase.RETURNED_BITMAP_PROBES
            verifySyntheticBitmap(requireNotNull(first.capturedBitmap))
            phase = FailurePhase.RETURNED_OWNED_ROW
            assertOwnedRow(createdRows.single(), "AFTER_PICKER_RETURN")
            check(first.visibleCount == 0 && first.detections.isEmpty() && emptyInventory())
            Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_PICKER_OWNED_SYNTHETIC $language $profile $theme package=$pickerPackage points=17")
            marker("ACTUAL_PICKER_REVIEW_READY")

            // These are actual selectable destination nodes, not mock buttons.
            // Compact visual text is intentionally absent from accessibility
            // semantics; the full original localized names must remain.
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
                val state = vm.uiState.value
                verifySyntheticBitmap(requireNotNull(state.capturedBitmap))
                check(state.generation == first.generation &&
                    state.capturedBitmap === first.capturedBitmap &&
                    state.scanStatus == PhotoScanStatus.MANUAL_REVIEW &&
                    state.detections == first.detections && state.visibleCount == 0 &&
                    state.canCommitReview && vm.pickerOutstanding.value == null &&
                    emptyInventory() && nativeUnmapped() && !app.nativeEngine.modelReady.value &&
                    app.nativeEngine.detectorEpoch() == null && offline() &&
                    app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                    !SyncPreferences(app).readState().config.enabled)
            }
            suspend fun checkRoute(tab: NavigationTab) {
                await("actual destination ${tab.name}") {
                    safeWindow() && when (tab) {
                        NavigationTab.SNAP_VERIFY -> visibleText(R.string.manual_photo_title) &&
                            vm.uiState.value.isManualReview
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

            phase = FailurePhase.LOCAL_CAPTURE
            // Capture exactly one unmodified actual screen with all four nav
            // targets in the owned synthetic review. The full item geometry is
            // checked before and after saving the very same raster. Visual
            // label fit still requires inspection of this original PNG.
            await("own foreground with hidden IME for navigation capture") { safeWindow() }
            instrumentation.waitForIdleSync()
            device.waitForIdle()
            val before = checkTabs(NavigationTab.SNAP_VERIFY)
            val shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                check(shot.width == expectedWidth * 2 && shot.height == expectedHeight * 2)
                val after = checkTabs(NavigationTab.SNAP_VERIFY)
                check(before == after && safeWindow())
                val gallery = File(app.filesDir, "adaptive-navigation-gallery")
                check(gallery.mkdir() && gallery.list().orEmpty().isEmpty())
                val name = "$language-$profile-$theme-navigation.png"
                val file = File(gallery, name)
                check(!file.exists())
                java.io.FileOutputStream(file).use { out ->
                    check(shot.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
                check(file.isFile && file.length() in 24..4_000_000 &&
                    gallery.list().orEmpty().toSet() == setOf(name))
                after.forEach { (tab, r) ->
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CAPTURE_RECT $language $profile $theme ${tab.name} $r")
                }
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
            // Preserve any original test failure, and distinguish exact row
            // evidence immediately before/after finish and after one bounded
            // settling interval. No cleanup of an unknown or unstable row.
            var cleanupFailure: FailureSnapshot? = null
            fun recordCleanupFailure(at: FailurePhase, failure: Throwable) {
                if (cleanupFailure == null) cleanupFailure = snapshot(FailureOrigin.CLEANUP, at, failure)
            }
            fun cleanupStep(at: FailurePhase, action: () -> Unit) {
                try { action() } catch (failure: Throwable) { recordCleanupFailure(at, failure) }
            }
            cleanupStep(FailurePhase.CLEANUP_ROWS) {
                check(createdRows.size <= 1)
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_ROWS $language $profile $theme count=${createdRows.size}")
            }
            fun collect(at: FailurePhase): List<RowProbe>? = try {
                createdRows.map { row -> reportProbe(at.name, row) }
            } catch (failure: Throwable) {
                recordCleanupFailure(at, failure)
                null
            }
            val before = collect(FailurePhase.BEFORE_FINISH)
            cleanupStep(FailurePhase.FINISH_ACTIVITY) { instrumentation.runOnMainSync { activity?.finish() } }
            val immediate = collect(FailurePhase.AFTER_FINISH)
            // Do not poll or retry the test. The extra fixed observation can
            // distinguish a sustained visibility failure from short transition.
            cleanupStep(FailurePhase.SETTLE_WAIT) { android.os.SystemClock.sleep(250) }
            val settled = collect(FailurePhase.AFTER_SETTLE)
            for ((index, row) in createdRows.withIndex()) cleanupStep(FailurePhase.BEFORE_DELETE) {
                val allExact = before?.getOrNull(index)?.exact == true &&
                    immediate?.getOrNull(index)?.exact == true && settled?.getOrNull(index)?.exact == true
                if (!allExact || cleanupFailure != null) {
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_DISPOSITION $language $profile $theme result=HELD_UNVERIFIED")
                    recordCleanupFailure(FailurePhase.BEFORE_DELETE,
                        IllegalStateException("Cleanup held: exact stable ownership not established"))
                } else if (primaryFailure != null) {
                    // A failed diagnostic must not introduce another media write.
                    Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_DISPOSITION $language $profile $theme result=HELD_PRIMARY")
                } else {
                    // The original deletion is allowed only after a new exact
                    // read of the same sole URI. A mismatch holds the row.
                    if (!reportProbe("BEFORE_DELETE", row).exact) {
                        Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_DISPOSITION $language $profile $theme result=HELD_UNVERIFIED")
                        error("Cleanup held: final exact ownership not established")
                    }
                    try {
                        check(resolver.delete(row.first, null, null) == 1) { "Exact synthetic cleanup count failed" }
                        Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_DISPOSITION $language $profile $theme result=DELETED_EXACT")
                    } catch (failure: Throwable) {
                        Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_DISPOSITION $language $profile $theme result=DELETE_ERROR")
                        throw failure
                    }
                }
            }
            val primary = primaryFailure
            cleanupStep(FailurePhase.CLEANUP_FINAL) {
                Log.i("ShelfPulseMarkerQA", "SHELFPULSE_NAV_CLEANUP_FINAL $language $profile $theme " +
                    "primary=${primary?.kind?.name ?: "NONE"} " +
                    "cleanup=${cleanupFailure?.kind?.name ?: "NONE"} " +
                    "cleanupPhase=${cleanupFailure?.phase?.name ?: "NONE"}")
            }
            // Original primary wins if both failed. Cleanup is reported by
            // fixed scalar classification, never as a raw suppressed cause.
            val failure = primary ?: cleanupFailure
            if (failure != null) throw SanitizedDiagnosticFailure(failure)
        }
    }
}
