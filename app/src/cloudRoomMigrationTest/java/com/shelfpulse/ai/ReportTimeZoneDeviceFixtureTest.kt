package com.shelfpulse.ai

import android.content.Context
import android.content.ContextWrapper
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.shelfpulse.ai.ui.components.ReportTimeZoneDialog
import java.util.TimeZone
import java.util.UUID
import androidx.core.os.LocaleListCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.storage.ReportTimeZoneStorage
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.ui.screens.HistoryPhotoPreview
import com.shelfpulse.ai.ui.screens.HistoryPhotoPreviewBody
import com.shelfpulse.ai.ui.screens.loadHistoryPhotoPreview
import com.shelfpulse.ai.ui.theme.Slate900
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ReportTimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.shelfpulse.ai.ui.viewmodel.runBulkCsvShare
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant

/** Synthetic, model-free device assertions. Run only on a disposable offline QA emulator. */
@RunWith(AndroidJUnit4::class)
class ReportTimeZoneDeviceFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    private fun requireFixture() {
        check(BuildConfig.MODEL_FREE && context.packageName == "com.shelfpulse.ai.emulator")
        check(context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null)
        check((context.applicationContext as ShelfPulseApplication).nativeEngine.modelReady.value.not())
        check(File("/proc/self/maps").useLines { lines -> lines.none { it.contains("lib_shelfpulse_native.so") } })
    }

    @Test fun narrowPhotoPreservesIndependentTimestampLine() {
        requireFixture()
        val original = Bitmap.createBitmap(120, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val session = InventorySession(id = 1, timestamp = Instant.parse("2026-03-08T07:00:00Z").toEpochMilli(),
            shelfLocation = "Shelf", totalCount = 0)
        val zone = ReportTimeZone.resolve("America/New_York")
        val short = ExportManager.createAnnotatedBitmap(original, session, emptyList(), zone)
        val long = ExportManager.createAnnotatedBitmap(original, session.copy(shelfLocation = "Long label ".repeat(70)),
            emptyList(), zone)
        val other = ExportManager.createAnnotatedBitmap(original, session, emptyList(), ReportTimeZone.resolve("Asia/Aden"))
        try {
            assertEquals(original.width, long.width)
            assertEquals(original.height, long.height)
            assertEquals(Color.BLACK, original.getPixel(5, 190))
            var bright = 0
            var changed = 0
            for (y in 180 until 200) for (x in 0 until 120) {
                val pixel = short.getPixel(x, y)
                assertEquals(pixel, long.getPixel(x, y))
                if (Color.red(pixel) > 150) bright++
                if (pixel != other.getPixel(x, y)) changed++
            }
            assertTrue("Date glyphs must be visible in their own line", bright > 0)
            assertTrue("Changing time zone must change the rendered date line", changed > 0)
        } finally {
            short.recycle(); long.recycle(); other.recycle(); original.recycle()
        }
    }

    /** A real Android cache-write failure in a unique fixture-owned directory.
     * The shared preparation/launch boundary, not a fake CSV exporter, handles it.
     * No actual chooser is opened; the failure callback stands in for the Toast. */
    @Test fun bulkCsvFailureAndCancellationStayWithinReportBoundary() {
        requireFixture()
        val fixtureRoot = File(context.cacheDir, "bulk-csv-failure-${UUID.randomUUID()}")
        check(fixtureRoot.mkdir())
        try {
            val collision = File(fixtureRoot, "exports")
            check(collision.createNewFile())
            collision.writeText("fixture-owned sentinel")
            val cacheContext = object : ContextWrapper(context) {
                override fun getCacheDir(): File = fixtureRoot
            }
            val sessions = listOf(InventorySession(id = 1, shelfLocation = "Synthetic shelf", totalCount = 1))
            var failures = 0
            var launches = 0
            runBlocking(Dispatchers.IO) {
                runBulkCsvShare(
                    createReport = { ExportManager.exportAllSessionsCsv(cacheContext, sessions) },
                    launchShare = { launches++ },
                    onFailure = { failures++ }
                )
                assertEquals(0, launches)
                assertEquals(1, failures)
                assertEquals("fixture-owned sentinel", collision.readText())
                assertEquals(listOf("exports"), fixtureRoot.list()?.toList())

                // A successful preparation passes its exact result to the chooser.
                runBulkCsvShare(
                    createReport = { "prepared" },
                    launchShare = { assertEquals("prepared", it); launches++ },
                    onFailure = { failures++ }
                )
                assertEquals(1, launches)
                assertEquals(1, failures)

                // The platform chooser can be unavailable after a successful write.
                runBulkCsvShare(
                    createReport = { "prepared" },
                    launchShare = { throw ActivityNotFoundException() },
                    onFailure = { failures++ }
                )
                assertEquals(2, failures)

                // Do not mistake either cancellation for a user-visible failure.
                val cancelled = CancellationException("fixture cancellation")
                val creationCancellation = try {
                    runBulkCsvShare<String>(
                        createReport = { throw cancelled },
                        launchShare = { launches++ },
                        onFailure = { failures++ }
                    )
                    null
                } catch (e: CancellationException) { e }
                assertSame(cancelled, creationCancellation)
                val launchCancellation = try {
                    runBulkCsvShare(
                        createReport = { "prepared" },
                        launchShare = { throw cancelled },
                        onFailure = { failures++ }
                    )
                    null
                } catch (e: CancellationException) { e }
                assertSame(cancelled, launchCancellation)
                assertEquals(1, launches)
                assertEquals(2, failures)
            }
        } finally {
            // Delete only the unique directory this fixture created.
            check(fixtureRoot.deleteRecursively())
        }
        requireFixture()
    }

    /** Real Android missing/corrupt/valid photo decoding and the actual preview
     * content transitioning out of loading; no live inventory or real evidence. */
    @Test fun historyPhotoReadFailureEndsLoadingInBothLanguages() {
        requireFixture()
        val root = File(context.cacheDir, "history-photo-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        val oldFont = shell("settings get system font_scale")
        val oldSize = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val oldDensity = Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val oldLocales = AppCompatDelegate.getApplicationLocales()
        try {
            val missing = File(root, "missing.jpg")
            val corrupt = File(root, "corrupt.jpg").apply { writeText("not a JPEG") }
            val valid = File(root, "valid.jpg")
            val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.BLACK)
                valid.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
            } finally { bitmap.recycle() }
            runBlocking(Dispatchers.IO) {
                assertSame(HistoryPhotoPreview.Unavailable,
                    loadHistoryPhotoPreview { SessionPhotoStore.loadPhoto(missing.absolutePath) })
                assertSame(HistoryPhotoPreview.Unavailable,
                    loadHistoryPhotoPreview { SessionPhotoStore.loadThumbnail(corrupt.absolutePath, 320, 180) })
                val ready = loadHistoryPhotoPreview { SessionPhotoStore.loadPhoto(valid.absolutePath) }
                assertTrue("Valid evidence must remain previewable", ready is HistoryPhotoPreview.Ready)
                val decoded = (ready as HistoryPhotoPreview.Ready).bitmap
                try { assertEquals(32, decoded.width); assertEquals(24, decoded.height) }
                finally { decoded.recycle() }
                assertSame(HistoryPhotoPreview.Unavailable,
                    loadHistoryPhotoPreview { throw IllegalStateException("synthetic read failure") })
                val cancellation = CancellationException("fixture cancellation")
                val caught = try {
                    loadHistoryPhotoPreview { throw cancellation }
                    null
                } catch (e: CancellationException) { e }
                assertSame(cancellation, caught)
            }

            shell("wm size 480x800")
            shell("wm density 240")
            shell("settings put system font_scale 1.3")
            for (lang in listOf("en", "ar")) {
                instrumentation.runOnMainSync {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
                }
                val activity = instrumentation.startActivitySync(Intent(context, com.shelfpulse.ai.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    as com.shelfpulse.ai.ui.MainActivity
                try {
                    instrumentation.waitForIdleSync()
                    val config = activity.resources.configuration
                    assertEquals(lang, config.locales[0].language)
                    assertEquals(1.3f, config.fontScale, 0.03f)
                    assertTrue(config.screenWidthDp in 1..340)
                    instrumentation.runOnMainSync {
                        activity.setContent {
                            MaterialTheme {
                                Surface(color = Slate900) {
                                    var preview by remember { mutableStateOf<HistoryPhotoPreview>(HistoryPhotoPreview.Loading) }
                                    LaunchedEffect(Unit) {
                                        preview = loadHistoryPhotoPreview {
                                            withContext(Dispatchers.IO) {
                                                SessionPhotoStore.loadPhoto(corrupt.absolutePath)
                                            }
                                        }
                                    }
                                    HistoryPhotoPreviewBody(preview)
                                }
                            }
                        }
                    }
                    val expected = activity.getString(R.string.history_photo_unavailable)
                    val notice = waitFor(expected) { textMatches(it, expected) }
                    val bounds = Rect().also(notice::getBoundsInScreen)
                    val window = checkNotNull(automation.rootInActiveWindow)
                    assertEquals(context.packageName, window.packageName.toString())
                    assertTrue(!bounds.isEmpty && Rect().also(window::getBoundsInScreen).contains(bounds))
                    assertNull("A completed unreadable photo is not still loading", find(window) {
                        it.className?.toString() == "android.widget.ProgressBar" || it.rangeInfo != null
                    })
                } finally { instrumentation.runOnMainSync { activity.finish() } }
            }
        } finally {
            instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocales) }
            shell(if (oldFont == "null") "settings delete system font_scale" else "settings put system font_scale $oldFont")
            shell(if (oldSize == null) "wm size reset" else "wm size $oldSize")
            shell(if (oldDensity == null) "wm density reset" else "wm density $oldDensity")
            check(root.deleteRecursively())
        }
        requireFixture()
    }

    private fun shell(command: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }.trim()

    private fun find(root: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.isVisibleToUser && predicate(root)) return root
        for (i in 0 until root.childCount) find(root.getChild(i), predicate)?.let { return it }
        return null
    }

    // Report only bounded synthetic structure, never arbitrary text or screenshots.
    private fun diagnostic(label: String): String {
        val root = automation.rootInActiveWindow ?: return "root=null"
        val lines = mutableListOf<String>()
        var seen = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++seen > 96 || depth > 12) return
            if (lines.size < 24) {
                val bounds = Rect().also(node::getBoundsInScreen)
                val matches = textMatches(node, label)
                if (matches || node.isClickable || node.isScrollable || node.isEditable) {
                    lines += "d=$depth class=${node.className} target=${node.packageName == context.packageName}" +
                        " match=$matches visible=${node.isVisibleToUser} enabled=${node.isEnabled}" +
                        " clickable=${node.isClickable} selected=${node.isSelected} checked=${node.isChecked}" +
                        " clickAction=${node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }}" +
                        " bounds=$bounds"
                }
            }
            for (i in 0 until minOf(node.childCount, 24)) {
                if (seen >= 96) break
                node.getChild(i)?.let { visit(it, depth + 1) }
            }
        }
        visit(root, 0)
        val rootBounds = Rect().also(root::getBoundsInScreen)
        return "rootTarget=${root.packageName == context.packageName} rootClass=${root.className}" +
            " rootBounds=$rootBounds visited=$seen candidates=${lines.joinToString("; ")}"
    }

    private fun waitFor(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < end) {
            val root = automation.rootInActiveWindow
            if (root?.packageName == context.packageName) {
                find(root, predicate)?.let { return it }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("Missing visible UI element: $label; ${diagnostic(label)}")
    }

    private fun textMatches(node: AccessibilityNodeInfo, label: String) =
        listOfNotNull(node.text, node.contentDescription).any { it.toString().contains(label) }

    // Compose may expose a label on a child and ACTION_CLICK on its
    // merged/selectable ancestor. Require a visible, enabled, same-app
    // action node rather than requiring isClickable on the label itself.
    private fun actionOwner(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        generateSequence(node) { it.parent }.take(6).firstOrNull { candidate ->
            candidate.packageName == context.packageName && candidate.isVisibleToUser &&
                candidate.isEnabled && candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        }

    private fun tap(node: AccessibilityNodeInfo) {
        val owner = actionOwner(node) ?: throw AssertionError("Visible label has no enabled click action")
        assertTrue("Accessibility click rejected", owner.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun findHistorySetting(historyLabel: String, settingLabel: String) {
        val history = waitFor(historyLabel) { textMatches(it, historyLabel) && actionOwner(it) != null }
        tap(history)
        repeat(8) {
            val root = automation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }
            find(root) { textMatches(it, settingLabel) && actionOwner(it) != null }?.let { tap(it); return }
            val list = find(root) { it.isScrollable &&
                it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
            if (list != null) list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(300)
        }
        throw AssertionError("Report time zone setting not visible; ${diagnostic(settingLabel)}")
    }

    @Test fun compactEnglishAndArabicPickerRetainsSelectedZone() {
        requireFixture()
        val storage = ReportTimeZoneStorage(context)
        val prior = storage.read()
        val oldFont = shell("settings get system font_scale")
        val oldSize = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val oldDensity = Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val oldLocales = AppCompatDelegate.getApplicationLocales()
        val app = context.applicationContext as ShelfPulseApplication
        try {
            check(runBlocking { storage.save(null) })
            shell("wm size 480x800")
            shell("wm density 240")
            shell("settings put system font_scale 1.3")
            for ((lang, target) in listOf("en" to "Aden", "ar" to "عدن")) {
                instrumentation.runOnMainSync {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
                }
                val activity = instrumentation.startActivitySync(Intent(context, com.shelfpulse.ai.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                try {
                    instrumentation.waitForIdleSync()
                    val config = activity.resources.configuration
                    assertEquals(lang, config.locales[0].language)
                    assertEquals(1.3f, config.fontScale, 0.03f)
                    assertTrue("Expected compact width, got ${config.screenWidthDp}", config.screenWidthDp in 1..340)
                    val history = activity.getString(R.string.tab_history)
                    val setting = activity.getString(R.string.report_timezone_title)
                    val device = activity.getString(R.string.report_timezone_device)
                    check(runBlocking { storage.save(null) })
                    findHistorySetting(history, setting)
                    waitFor(device) { textMatches(it, device) }
                    val edit = waitFor("time-zone search") { it.isEditable }
                    assertTrue(edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target)
                    }))
                    tap(waitFor("Asia/Aden") { textMatches(it, "Asia/Aden") })
                    val end = SystemClock.uptimeMillis() + 8_000
                    while (storage.read() != "Asia/Aden" && SystemClock.uptimeMillis() < end) SystemClock.sleep(100)
                    assertEquals("Asia/Aden", storage.read())
                    // Reopen from the real History surface; selected choice survived dialog disposal.
                    tap(waitFor(setting) { textMatches(it, setting) && actionOwner(it) != null })
                    val reopened = waitFor("time-zone search") { it.isEditable }
                    assertTrue(reopened.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, target)
                    }))
                    val row = waitFor("selected Asia/Aden") { textMatches(it, "Asia/Aden") }
                    generateSequence(row) { it.parent }.take(4).any { it.isChecked || it.isSelected }
                        .also { assertTrue("Retained zone must be selected", it) }
                    assertEquals("Asia/Aden", storage.read())
                } finally { instrumentation.runOnMainSync { activity.finish() } }
            }
            check(!app.nativeEngine.modelReady.value)
        } finally {
            check(runBlocking { storage.save(prior) })
            instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocales) }
            shell(if (oldFont == "null") "settings delete system font_scale" else "settings put system font_scale $oldFont")
            shell(if (oldSize == null) "wm size reset" else "wm size $oldSize")
            shell(if (oldDensity == null) "wm density reset" else "wm density $oldDensity")
        }
    }

    /** Render an explicit failed UI state on the isolated emulator. This verifies
     * layout and accessibility, not a simulated persistence failure. The storage
     * transaction failure path is independently covered in ReportTimeZoneTest. */
    @Test fun compactPickerSaveErrorRemainsVisible() {
        requireFixture()
        val storage = ReportTimeZoneStorage(context)
        val prior = storage.read()
        val oldFont = shell("settings get system font_scale")
        val oldSize = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val oldDensity = Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val oldLocales = AppCompatDelegate.getApplicationLocales()
        try {
            shell("wm size 480x800")
            shell("wm density 240")
            shell("settings put system font_scale 1.3")
            for (lang in listOf("en", "ar")) {
                instrumentation.runOnMainSync {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
                }
                val activity = instrumentation.startActivitySync(Intent(context, com.shelfpulse.ai.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    as com.shelfpulse.ai.ui.MainActivity
                try {
                    instrumentation.waitForIdleSync()
                    val config = activity.resources.configuration
                    assertEquals(lang, config.locales[0].language)
                    assertEquals(1.3f, config.fontScale, 0.03f)
                    assertTrue(config.screenWidthDp in 1..340)
                    instrumentation.runOnMainSync {
                        activity.setContent {
                            MaterialTheme {
                                // A selected RadioButton intentionally has no ACTION_CLICK in Compose a11y.
                                // Use a deterministic custom render choice so the device option is unselected.
                                // This does not alter the actual persisted preference.
                                ReportTimeZoneDialog("Asia/Aden", TimeZone.getTimeZone("America/New_York"), saving = false, failed = true,
                                    onSelect = { error("Fixture must not persist a choice") }, onDismiss = {})
                            }
                        }
                    }
                    val message = activity.getString(R.string.report_timezone_save_failed)
                    val visible = waitFor(message) { textMatches(it, message) }
                    val messageBounds = Rect().also(visible::getBoundsInScreen)
                    val windowBounds = Rect().also(checkNotNull(automation.rootInActiveWindow)::getBoundsInScreen)
                    assertTrue("Error must have a visible nonempty region", !messageBounds.isEmpty)
                    assertTrue("Error must remain inside the dialog", windowBounds.contains(messageBounds))
                    val device = activity.getString(R.string.report_timezone_device)
                    val edit = waitFor("time-zone search") { it.isEditable && it.isEnabled }
                    val query = "America/New York"
                    assertTrue(edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
                    }))
                    waitFor(query) { it.isEditable && it.text?.toString() == query }
                    // Wait for the filtered custom zone option, not the device row's
                    // detail containing the same ID. This rules out stale unfiltered UI.
                    waitFor("filtered New York option") {
                        textMatches(it, "America/New_York") && actionOwner(it)?.let { owner ->
                            find(owner) { child -> textMatches(child, device) } == null
                        } == true
                    }
                    val deviceRow = waitFor(device) { textMatches(it, device) && actionOwner(it) != null }
                    val owner = checkNotNull(actionOwner(deviceRow))
                    val ownerBounds = Rect().also(owner::getBoundsInScreen)
                    // Do not count a clipped label or a partial touch target as a working option.
                    val minTouchPx = (48f * activity.resources.displayMetrics.density).toInt()
                    assertTrue("Device option must retain its 48dp target", ownerBounds.height() >= minTouchPx)
                    assertTrue("Device option must be fully within the dialog", windowBounds.contains(ownerBounds))
                    assertEquals("Rendered failure must not persist anything", prior, storage.read())
                } finally { instrumentation.runOnMainSync { activity.finish() } }
            }
        } finally {
            instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocales) }
            shell(if (oldFont == "null") "settings delete system font_scale" else "settings put system font_scale $oldFont")
            shell(if (oldSize == null) "wm size reset" else "wm size $oldSize")
            shell(if (oldDensity == null) "wm density reset" else "wm density $oldDensity")
        }
    }
}
