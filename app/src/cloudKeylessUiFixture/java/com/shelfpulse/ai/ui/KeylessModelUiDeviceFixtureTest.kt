package com.shelfpulse.ai.ui

import android.graphics.Rect
import android.graphics.Bitmap
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.BuildConfig
import com.shelfpulse.ai.R
import com.shelfpulse.ai.ShelfPulseApplication
import com.shelfpulse.ai.modeldownload.ModelCatalogContract
import com.shelfpulse.ai.nativebridge.ModelBuildProfile
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** Qualification-only real Activity, actual Android accessibility tree, no models or provider hooks. */
@RunWith(AndroidJUnit4::class)
class KeylessModelUiDeviceFixtureTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    private fun need(value: Boolean) {
        if (!value) throw AssertionError("Keyless model UI fixture HOLD")
    }

    private fun marker(value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("shelfpulse_keyless_ui", value) })
    }

    private fun modelAbsent() {
        val app = target.applicationContext as ShelfPulseApplication
        need(!app.nativeEngine.modelReady.value)
        for (name in listOf("download_catalog_journal_v1", "downloaded_ncnn_v1", "packaged_ncnn_v1")) {
            val missing = try {
                Os.lstat(File(app.filesDir, name).path)
                false
            } catch (e: ErrnoException) { e.errno == OsConstants.ENOENT }
            need(missing)
        }
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        do {
            instrumentation.waitForIdleSync()
            if (predicate()) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        need(false)
    }

    // Retain only nodes from the owned active window. Bound traversal and
    // never inject a coordinate or accept a foreign/system dialog.
    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = automation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != target.packageName) return emptyList()
        return ownedNodes(root)
    }

    private fun ownedNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            if (result.size + pending.size > 2048) throw AssertionError("Keyless model UI fixture HOLD")
            val node = pending.removeFirst()
            if (node.packageName?.toString() != target.packageName || node.windowId != root.windowId) {
                throw AssertionError("Keyless model UI fixture HOLD")
            }
            result.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
        }
        return result
    }

    private fun matches(node: AccessibilityNodeInfo, text: String): Boolean =
        node.text?.toString() == text || node.contentDescription?.toString() == text

    private fun visible(node: AccessibilityNodeInfo): Boolean =
        node.isVisibleToUser && Rect().also(node::getBoundsInScreen).let { it.width() > 0 && it.height() > 0 }

    private fun shown(text: String): Boolean = nodes().any { matches(it, text) && visible(it) }

    private fun click(text: String, scrollHistory: Boolean = false, forbidden: String? = null,
                      snapshotGuard: ((List<AccessibilityNodeInfo>) -> Boolean)? = null) {
        var clicked = false
        repeat(if (scrollHistory) 8 else 1) {
            if (clicked) return
            val deadline = SystemClock.elapsedRealtime() + 2_000L
            do {
                val all = nodes()
                if (snapshotGuard != null) need(snapshotGuard(all))
                if (forbidden != null) need(all.none { matches(it, forbidden) && visible(it) })
                val matching = all.filter { matches(it, text) && visible(it) }
                val actions = matching.mapNotNull { item ->
                    var node: AccessibilityNodeInfo? = item
                    var result: AccessibilityNodeInfo? = null
                    var depth = 0
                    while (node != null && depth++ < 5) {
                        val candidate = node
                        if (candidate.packageName?.toString() != target.packageName ||
                            candidate.windowId != item.windowId) break
                        if (candidate.isClickable && candidate.isEnabled && visible(candidate)) {
                            result = candidate
                            break
                        }
                        node = candidate.parent
                    }
                    result
                }.distinct()
                if (actions.size == 1) {
                    if (snapshotGuard != null) need(matching.size == 1 && actions.single() in all)
                    need(actions.single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    clicked = true
                    return
                }
                if (actions.size > 1) need(false)
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            if (scrollHistory) {
                val scrollNodes = nodes()
                if (snapshotGuard != null) need(snapshotGuard(scrollNodes))
                val scroll = scrollNodes.filter { visible(it) && it.isScrollable &&
                    it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
                need(scroll.size == 1)
                need(scroll.single().performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                instrumentation.waitForIdleSync()
            }
        }
        need(clicked)
    }

    private fun selected(text: String): Boolean = selectedIn(nodes(), text)

    private fun selectedIn(owned: List<AccessibilityNodeInfo>, text: String): Boolean = owned.any { item ->
        if (!matches(item, text) || !visible(item)) false else {
            var node: AccessibilityNodeInfo? = item
            var result = false
            var depth = 0
            while (node != null && depth++ < 5) {
                val candidate = node
                if (candidate.windowId != item.windowId || candidate.packageName?.toString() != target.packageName) break
                if (candidate.isSelected && visible(candidate)) { result = true; break }
                node = candidate.parent
            }
            result
        }
    }

    /**
     * Failure-only diagnostic of the current MainActivity's own Compose decor.
     * This does not establish foreground visibility or absence of a separate
     * Dialog window. Never force layout, focus, semantics actions or callbacks.
     * Must run inside ActivityScenario.onActivity on the main thread.
     */
    private fun currentMainSemantics(activity: MainActivity, locale: String,
                                     unavailable: String, title: String, noTrust: String,
                                     importLabel: String, close: String): String {
        val decor = activity.window.decorView
        if (activity.packageName != target.packageName ||
            activity.lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED ||
            !decor.isAttachedToWindow || !decor.isLaidOut || decor.width <= 0 || decor.height <= 0 ||
            decor.windowToken == null || decor.rootView !== decor ||
            activity.resources.configuration.locales[0].language != locale)
            return "unstable_tab_unknown_main_unknown"
        val views = java.util.ArrayDeque<View>().apply { add(decor) }
        val roots = mutableListOf<ViewRootForTest>()
        var count = 0
        while (views.isNotEmpty()) {
            val view = views.removeFirst()
            if (++count > 2048 || view.rootView !== decor)
                return "unstable_tab_unknown_main_unknown"
            if (view is ViewRootForTest) {
                if (view.view !== view || !view.isAttachedToWindow || view.windowToken != decor.windowToken ||
                    !view.isLifecycleInResumedState || view.hasPendingMeasureOrLayout ||
                    !view.isLaidOut || view.width <= 0 || view.height <= 0)
                    return "unstable_tab_unknown_main_unknown"
                roots.add(view)
            }
            if (view is ViewGroup) {
                if (count + views.size + view.childCount > 2048)
                    return "unstable_tab_unknown_main_unknown"
                for (i in 0 until view.childCount) views.add(view.getChildAt(i))
            }
        }
        if (roots.isEmpty()) return "none_tab_unknown_main_unknown"
        if (roots.size != 1) return "ambiguous_tab_unknown_main_unknown"
        val root = roots.single()
        val nodes = java.util.ArrayDeque<SemanticsNode>().apply {
            add(root.semanticsOwner.unmergedRootSemanticsNode)
        }
        val labels = listOf(R.string.tab_snap_verify, R.string.tab_live_scan,
            R.string.tab_video_audit, R.string.tab_history).map(activity::getString)
        if (labels.distinct().size != 4 || labels.any { it.isEmpty() })
            return "unstable_tab_unknown_main_unknown"
        val nav = List(4) { mutableListOf<Boolean>() }
        val expected = listOf(unavailable, title, noTrust, importLabel, close)
        val observed = BooleanArray(expected.size)
        count = 0
        val semanticIds = mutableSetOf<Int>()
        while (nodes.isNotEmpty()) {
            val node = nodes.removeFirst()
            if (++count > 2048 || !semanticIds.add(node.id)) return "unstable_tab_unknown_main_unknown"
            if (!node.layoutInfo.isAttached || !node.layoutInfo.isPlaced || node.layoutInfo.isDeactivated)
                continue
            val config = node.config
            if (!config.isClearingSemantics) {
                val children = node.children
                if (count + nodes.size + children.size > 2048)
                    return "unstable_tab_unknown_main_unknown"
                children.forEach(nodes::add)
            }
            val bounds = node.boundsInRoot
            if (!bounds.width.isFinite() || !bounds.height.isFinite() ||
                bounds.width <= 0f || bounds.height <= 0f) continue
            val desc = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            val texts = config.getOrNull(SemanticsProperties.Text).orEmpty()
            val selected = config.getOrNull(SemanticsProperties.Selected)
            if (selected != null) {
                for (i in labels.indices) if (desc == listOf(labels[i])) nav[i].add(selected)
            }
            for (i in expected.indices) if (desc.any { it == expected[i] } ||
                texts.any { it.text == expected[i] }) observed[i] = true
        }
        if (activity.window.decorView !== decor ||
            activity.lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED ||
            !root.isLifecycleInResumedState || root.hasPendingMeasureOrLayout || !root.view.isAttachedToWindow ||
            root.view.rootView !== decor || root.view.windowToken != decor.windowToken)
            return "unstable_tab_unknown_main_unknown"
        val tab = if (nav.any { it.size != 1 }) "unknown" else {
            val selected = nav.map { it.single() }
            when (selected.count { it }) {
                0 -> "none"
                1 -> listOf("snap", "live", "video", "history")[selected.indexOf(true)]
                else -> "ambiguous"
            }
        }
        return "owned_tab_" + tab + "_main_" + observed.joinToString("") { if (it) "1" else "0" }
    }

    /** A screenshot is test evidence only, after exact owned dialog proof. */
    private fun capture(locale: String, theme: String, message: String, close: String) {
        need(shown(message) && shown(close))
        val output = File(target.cacheDir, "keyless-ui-$locale-$theme.png")
        val bitmap = automation.takeScreenshot() ?: throw AssertionError("Keyless model UI fixture HOLD")
        try {
            need(bitmap.width in 300..3000 && bitmap.height in 300..3000)
            Files.newOutputStream(output.toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE).use { need(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        need(output.length() in 1..8_388_608L)
    }

    private fun pressBack() {
        need(nodes().isNotEmpty())
        need(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        instrumentation.waitForIdleSync()
    }

    /**
     * Distinct Arabic/dark compact case: actual owned model-free UI only.
     * No recreate, rotate, screenshot, alternate root, focus or model action.
     */
    @Test
    fun actualArabicDarkCompactInertFlows() {
        val args = InstrumentationRegistry.getArguments()
        val downloadable = BuildConfig.DOWNLOADABLE_ENGINE
        need(Build.VERSION.SDK_INT == 31 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        need(args.getString("fixture_locale") == "ar" && args.getString("fixture_theme") == "dark")
        need(target.packageName == if (downloadable) "com.shelfpulse.ai.keylessui" else "com.shelfpulse.ai.manualui")
        need(BuildConfig.MODEL_FREE != downloadable && !ModelCatalogContract.trustConfigured())
        val expectedProfile = if (downloadable) ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT else ModelBuildProfile.MANUAL_ONLY
        need(ModelBuildProfile.current == expectedProfile && expectedProfile.manualWorkspace)
        modelAbsent()
        marker("admission_pass")
        val storage = ShelfPulseThemeStorage(target)
        need(runBlocking { storage.save(ShelfPulseThemeMode.DARK) } && storage.read() == ShelfPulseThemeMode.DARK)
        instrumentation.runOnMainSync {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ar"))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await {
                var exact = false
                scenario.onActivity {
                    val config = it.resources.configuration
                    exact = config.locales[0].language == "ar" && config.layoutDirection == View.LAYOUT_DIRECTION_RTL &&
                        config.screenWidthDp in 320..420 && kotlin.math.abs(config.fontScale - 2f) < 0.1f
                }
                exact
            }
            fun label(res: Int): String {
                var value = ""
                scenario.onActivity { value = it.getString(res) }
                need(value.isNotEmpty())
                return value
            }
            val title = label(R.string.model_download_title)
            val noTrust = label(R.string.model_download_no_trust)
            val close = label(R.string.btn_close)
            val importLabel = label(R.string.btn_import_photo)
            val update = label(R.string.ota_title)
            val otaDescription = label(R.string.ota_description)
            val otaAutoCheck = label(R.string.ota_auto_check)
            val unavailable = label(if (downloadable) R.string.downloadable_model_unavailable else R.string.manual_model_unavailable)
            val snap = label(R.string.tab_snap_verify)
            val history = label(R.string.tab_history)
            val live = label(R.string.tab_live_scan)
            val video = label(R.string.tab_video_audit)
            val labels = listOf(title, noTrust, close, importLabel, update, otaDescription, otaAutoCheck,
                unavailable, snap, history, live, video)
            need(labels.distinct().size == labels.size)
            // All predicates consume one bounded current owned root snapshot.
            // Compact navigation provides the unique full label and Selected
            // on the same semantic control; no parent lookup/re-query needed.
            fun count(owned: List<AccessibilityNodeInfo>, text: String): Int =
                owned.count { visible(it) && matches(it, text) }
            fun exactSelected(owned: List<AccessibilityNodeInfo>, name: String): Boolean {
                val exact = owned.filter { visible(it) && matches(it, name) }
                return owned.isNotEmpty() && exact.size == 1 && exact.single().isSelected
            }
            fun absent(owned: List<AccessibilityNodeInfo>, vararg names: String): Boolean =
                owned.isNotEmpty() && names.all { count(owned, it) == 0 }
            fun exactSnap(owned: List<AccessibilityNodeInfo>): Boolean =
                exactSelected(owned, snap) && count(owned, importLabel) == 1 &&
                    absent(owned, title, noTrust, close)
            fun exactDialog(owned: List<AccessibilityNodeInfo>): Boolean =
                owned.isNotEmpty() && count(owned, title) == 1 &&
                    count(owned, noTrust) == 1 && count(owned, close) == 1
            fun exactHistoryReturn(owned: List<AccessibilityNodeInfo>): Boolean =
                exactSelected(owned, history) && absent(owned, noTrust, close)
            fun exactOtaDialog(owned: List<AccessibilityNodeInfo>): Boolean =
                owned.isNotEmpty() && count(owned, otaDescription) == 1 &&
                    count(owned, otaAutoCheck) == 1 && absent(owned, title, noTrust)
            fun exactManualHistoryReturn(owned: List<AccessibilityNodeInfo>): Boolean =
                exactSelected(owned, history) && absent(owned, otaDescription, otaAutoCheck, title, noTrust, close)
            fun exactDormantTab(owned: List<AccessibilityNodeInfo>, name: String): Boolean =
                exactSelected(owned, name) && count(owned, unavailable) == 1 &&
                    count(owned, title) == (if (downloadable) 1 else 0) && absent(owned, noTrust, close)
            fun tab(name: String) {
                click(name, snapshotGuard = { owned -> count(owned, name) == 1 && absent(owned, noTrust, close) })
                await { exactSelected(nodes(), name) }
            }
            fun open(name: String) {
                click(title, scrollHistory = true, snapshotGuard = { owned ->
                    exactSelected(owned, name) && count(owned, title) <= 1 && absent(owned, noTrust, close)
                })
                await { exactDialog(nodes()) }
                modelAbsent()
            }
            fun guardedBack(predicate: (List<AccessibilityNodeInfo>) -> Boolean) {
                need(predicate(nodes()))
                need(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                instrumentation.waitForIdleSync()
            }
            await { exactSnap(nodes()) }
            modelAbsent()
            marker("manual_snap_import_pass")
            await {
                var exact = false
                scenario.onActivity {
                    val config = it.resources.configuration
                    val expectedBar = android.graphics.Color.rgb(15, 23, 42)
                    exact = config.locales[0].language == "ar" && config.layoutDirection == View.LAYOUT_DIRECTION_RTL &&
                        config.screenWidthDp in 320..420 && kotlin.math.abs(config.fontScale - 2f) < 0.1f &&
                        storage.read() == ShelfPulseThemeMode.DARK &&
                        it.window.statusBarColor == expectedBar && it.window.navigationBarColor == expectedBar
                }
                exact && exactSnap(nodes())
            }
            modelAbsent()
            marker("arabic_rtl_dark_bars_pass")
            tab(history)
            if (downloadable) {
                open(history)
                marker("history_inert_dialog_pass")
                click(close, snapshotGuard = ::exactDialog)
                await { exactHistoryReturn(nodes()) }
                modelAbsent()
                marker("history_close_pass")
                open(history)
                guardedBack(::exactDialog)
                await { exactHistoryReturn(nodes()) }
                modelAbsent()
                marker("history_back_pass")
            } else {
                click(update, scrollHistory = true, forbidden = title, snapshotGuard = { owned ->
                    exactSelected(owned, history) && count(owned, update) <= 1 && absent(owned, title, noTrust, close)
                })
                await { exactOtaDialog(nodes()) }
                modelAbsent()
                guardedBack(::exactOtaDialog)
                await { exactManualHistoryReturn(nodes()) }
                modelAbsent()
                marker("manual_history_entry_absent_pass")
            }
            tab(live)
            await { exactDormantTab(nodes(), live) }
            modelAbsent()
            if (downloadable) {
                open(live)
                guardedBack(::exactDialog)
                await { exactDormantTab(nodes(), live) }
                modelAbsent()
                marker("live_back_same_tab_pass")
            } else marker("manual_live_unavailable_pass")
            tab(video)
            await { exactDormantTab(nodes(), video) }
            modelAbsent()
            if (downloadable) {
                open(video)
                guardedBack(::exactDialog)
                await { exactDormantTab(nodes(), video) }
                modelAbsent()
                marker("video_back_same_tab_pass")
            } else marker("manual_video_unavailable_pass")
            tab(snap)
            await { exactSnap(nodes()) }
            modelAbsent()
            marker("manual_snap_return_pass")
        }
        modelAbsent()
        marker("no_model_dirs_or_activation_pass")
    }

    @Test
    fun actualKeylessModelUi() = runUi(false)

    @Test
    fun actualKeylessModelUiUntilLiveRecreateDiagnostic() = runUi(true)

    private fun runUi(liveDiagnostic: Boolean) {
        fun diagnosticMark(value: String) {
            if (liveDiagnostic) marker(value)
        }
        val args = InstrumentationRegistry.getArguments()
        val locale = args.getString("fixture_locale") ?: ""
        val theme = args.getString("fixture_theme") ?: ""
        val downloadable = BuildConfig.DOWNLOADABLE_ENGINE
        need(Build.VERSION.SDK_INT == 31 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        need(locale in setOf("en", "ar") && theme in setOf("light", "dark"))
        if (liveDiagnostic) need(downloadable && locale == "en" && theme == "light")
        need(target.packageName == if (downloadable) "com.shelfpulse.ai.keylessui" else "com.shelfpulse.ai.manualui")
        need(BuildConfig.MODEL_FREE != downloadable && !ModelCatalogContract.trustConfigured())
        val expectedProfile = if (downloadable) ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT else ModelBuildProfile.MANUAL_ONLY
        need(ModelBuildProfile.current == expectedProfile && expectedProfile.manualWorkspace)
        modelAbsent()
        marker("admission_pass")
        val mode = if (theme == "light") ShelfPulseThemeMode.LIGHT else ShelfPulseThemeMode.DARK
        val storage = ShelfPulseThemeStorage(target)
        need(runBlocking { storage.save(mode) } && storage.read() == mode)
        instrumentation.runOnMainSync {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(locale))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await {
                var actual = ""
                scenario.onActivity { actual = it.resources.configuration.locales[0].language }
                actual == locale
            }
            scenario.onActivity {
                need(it.resources.configuration.screenWidthDp in 320..420)
                need(kotlin.math.abs(it.resources.configuration.fontScale - 2f) < 0.1f)
            }
            fun label(res: Int): String {
                var value = ""
                scenario.onActivity { value = it.getString(res) }
                need(value.isNotEmpty())
                return value
            }
            val title = label(R.string.model_download_title)
            val noTrust = label(R.string.model_download_no_trust)
            val close = label(R.string.btn_close)
            val import = label(R.string.btn_import_photo)
            val update = label(R.string.ota_title)
            val unavailable = label(if (downloadable) R.string.downloadable_model_unavailable else R.string.manual_model_unavailable)
            await { shown(import) }
            need(!shown(title) && !shown(noTrust))
            marker("manual_snap_import_pass")
            fun tab(res: Int) { val name = label(res); click(name); await { selected(name) } }
            fun open() {
                click(title, scrollHistory = true)
                await { shown(noTrust) && shown(close) }
                modelAbsent()
            }
            fun closeButton() {
                click(close)
                await { !shown(noTrust) }
            }
            tab(R.string.tab_history)
            if (downloadable) {
                open()
                capture(locale, theme, noTrust, close)
                marker("history_screenshot_pass")
                closeButton()
                await { selected(label(R.string.tab_history)) }
                marker("history_close_pass")
                open()
                pressBack()
                await { !shown(noTrust) && selected(label(R.string.tab_history)) }
                marker("history_back_pass")
            } else {
                // The independently present OTA button follows the proposed
                // model-entry position. Reaching it proves the intervening
                // utility row does not expose the new entry in manual mode.
                val otaDescription = label(R.string.ota_description)
                val otaAutoCheck = label(R.string.ota_auto_check)
                click(update, scrollHistory = true, forbidden = title)
                await {
                    val owned = nodes()
                    owned.count { visible(it) && matches(it, otaDescription) } == 1 &&
                        owned.count { visible(it) && matches(it, otaAutoCheck) } == 1 &&
                        owned.none { visible(it) && (matches(it, title) || matches(it, noTrust)) }
                }
                pressBack()
                await {
                    selected(label(R.string.tab_history)) && !shown(otaDescription) &&
                        !shown(otaAutoCheck) && !shown(title) && !shown(noTrust)
                }
                modelAbsent()
                marker("manual_history_entry_absent_pass")
            }
            if (liveDiagnostic) {
                diagnosticMark("diag_live_tab_label_begin")
                val name = label(R.string.tab_live_scan)
                diagnosticMark("diag_live_tab_click_begin")
                click(name)
                diagnosticMark("diag_live_tab_click_pass")
                await { selected(name) }
                diagnosticMark("diag_live_tab_selected_pass")
            } else tab(R.string.tab_live_scan)
            diagnosticMark("diag_live_unavailable_begin")
            await { shown(unavailable) }
            diagnosticMark("diag_live_unavailable_pass")
            if (downloadable) {
                if (liveDiagnostic) {
                    diagnosticMark("diag_live_open_click_begin")
                    click(title, scrollHistory = true)
                    diagnosticMark("diag_live_open_click_pass")
                    await { shown(noTrust) && shown(close) }
                    diagnosticMark("diag_live_open_dialog_pass")
                    modelAbsent()
                    diagnosticMark("diag_live_open_model_absent_pass")
                } else open()
                // Actual Activity recreation must not restore modal or intent.
                diagnosticMark("diag_live_recreate_begin")
                // Capture only an opaque identity comparison operand, never retain the Activity.
                var priorIdentity: Int? = null
                var priorDialogWindowId: Int? = null
                if (liveDiagnostic) {
                    try { scenario.onActivity { priorIdentity = System.identityHashCode(it) } }
                    catch (_: AssertionError) { }
                    catch (_: RuntimeException) { }
                    try {
                        val root = automation.rootInActiveWindow
                        if (root != null && root.packageName?.toString() == target.packageName) priorDialogWindowId = root.windowId
                    } catch (_: RuntimeException) { }
                }
                scenario.recreate()
                diagnosticMark("diag_live_recreate_returned")
                diagnosticMark("diag_live_recreate_state_begin")
                try {
                    await { shown(unavailable) && shown(title) && !shown(noTrust) && selected(label(R.string.tab_live_scan)) }
                } catch (failure: AssertionError) {
                    if (liveDiagnostic) {
                        // Fixed categories only; the Activity sample and one owned root
                        // traversal are sequential, not an atomic restoration proof.
                        fun bit(value: Boolean) = if (value) "1" else "0"
                        var activityState = "unknown"
                        var labels: List<String>? = null
                        var semanticsState = "unknown_tab_unknown_main_unknown"
                        try {
                            scenario.onActivity { activity ->
                                val decor = activity.window.decorView
                                val config = activity.resources.configuration
                                val same = priorIdentity == System.identityHashCode(activity)
                                val identity = if (priorIdentity == null) "unknown" else if (same) "equal" else "different"
                                activityState = identity + "_" + listOf(
                                    activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED,
                                    decor.isAttachedToWindow,
                                    decor.isLaidOut && decor.width > 0 && decor.height > 0,
                                    activity.hasWindowFocus(),
                                    config.locales[0].language == locale,
                                    config.screenWidthDp in 320..420 && kotlin.math.abs(config.fontScale - 2f) < 0.1f,
                                    storage.read() == mode
                                ).joinToString("") { bit(it) }
                                labels = listOf(R.string.tab_snap_verify, R.string.tab_live_scan,
                                    R.string.tab_video_audit, R.string.tab_history).map(activity::getString)
                                semanticsState = try {
                                    currentMainSemantics(activity, locale, unavailable, title, noTrust, import, close)
                                } catch (_: AssertionError) { "unknown_tab_unknown_main_unknown" }
                                  catch (_: RuntimeException) { "unknown_tab_unknown_main_unknown" }
                            }
                        } catch (_: AssertionError) { activityState = "unknown"; labels = null }
                          catch (_: RuntimeException) { activityState = "unknown"; labels = null }
                        var rootKind = "unknown"
                        var windowRelation = "unknown"
                        var tabKind = "unknown"
                        var visibility = "unknown"
                        try {
                            val root = automation.rootInActiveWindow
                            rootKind = when {
                                root == null -> "null"
                                root.packageName?.toString() != target.packageName -> "foreign"
                                else -> {
                                    windowRelation = if (priorDialogWindowId == null) "unknown"
                                        else if (root.windowId == priorDialogWindowId) "equal" else "different"
                                    val owned = ownedNodes(root)
                                    val tabLabels = labels
                                    if (tabLabels != null && tabLabels.distinct().size == 4 &&
                                        tabLabels.none { it.isEmpty() }) {
                                        val selectedTabs = tabLabels.map { selectedIn(owned, it) }
                                        tabKind = when (selectedTabs.count { it }) {
                                            0 -> "none"
                                            1 -> listOf("snap", "live", "video", "history")[selectedTabs.indexOf(true)]
                                            else -> "ambiguous"
                                        }
                                    }
                                    visibility = listOf(unavailable, title, noTrust, import, close).map { text ->
                                        owned.any { matches(it, text) && visible(it) }
                                    }.joinToString("") { bit(it) }
                                    "owned"
                                }
                            }
                        } catch (_: AssertionError) { rootKind = "unknown"; windowRelation = "unknown"; tabKind = "unknown"; visibility = "unknown" }
                          catch (_: RuntimeException) { rootKind = "unknown"; windowRelation = "unknown"; tabKind = "unknown"; visibility = "unknown" }
                        diagnosticMark("diag_live_recreate_failure_activity_" + activityState +
                            "_root_" + rootKind + "_window_" + windowRelation + "_tab_" + tabKind + "_visibility_" + visibility + "_semantics_" + semanticsState)
                    }
                    throw failure
                }
                diagnosticMark("diag_live_recreate_state_pass")
                modelAbsent()
                marker("live_recreate_inert_pass")
                if (liveDiagnostic) return@use
                open()
                // Manifest handles orientation changes in-place. The dialog
                // may remain visible, but no operation or state is replayed.
                need(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90))
                try {
                    await {
                        var orientation = 0
                        scenario.onActivity { orientation = it.resources.configuration.orientation }
                        orientation == Configuration.ORIENTATION_LANDSCAPE
                    }
                    modelAbsent()
                    if (shown(noTrust)) pressBack()
                    await { !shown(noTrust) && selected(label(R.string.tab_live_scan)) }
                } finally {
                    need(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0))
                }
                await {
                    var orientation = 0
                    scenario.onActivity { orientation = it.resources.configuration.orientation }
                    orientation == Configuration.ORIENTATION_PORTRAIT
                }
                await { shown(unavailable) && shown(title) && !shown(noTrust) && selected(label(R.string.tab_live_scan)) }
                modelAbsent()
                marker("live_rotation_no_replay_pass")
            } else {
                need(!shown(title))
                marker("manual_live_unavailable_pass")
            }
            tab(R.string.tab_video_audit)
            await { shown(unavailable) }
            if (downloadable) {
                open()
                pressBack()
                await { shown(unavailable) && shown(title) && !shown(noTrust) && selected(label(R.string.tab_video_audit)) }
                marker("video_back_same_tab_pass")
            } else {
                need(!shown(title))
                marker("manual_video_unavailable_pass")
            }
            tab(R.string.tab_snap_verify)
            await { shown(import) }
            need(!shown(title) && !shown(noTrust))
            modelAbsent()
            marker("manual_snap_return_pass")
        }
        modelAbsent()
        marker("no_model_dirs_or_activation_pass")
    }
}
