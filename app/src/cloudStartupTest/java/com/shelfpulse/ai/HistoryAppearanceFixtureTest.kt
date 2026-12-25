package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.db.SessionDeletionOutcome
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Disposable API35/x86 actual History appearance, synthetic local Room row only. */
@RunWith(AndroidJUnit4::class)
class HistoryAppearanceFixtureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as ShelfPulseApplication
    private val device = UiDevice.getInstance(inst)
    private val storage = ShelfPulseThemeStorage(app)
    private val label = "QA SYNTHETIC HISTORY ONLY"
    private val product = "QA synthetic product"
    private val notes = "QA synthetic note; not an audited shelf"

    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("history_appearance_fixture", value) })

    private fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error(label)
    }
    private fun resumed(): MainActivity? {
        var result: MainActivity? = null
        inst.runOnMainSync {
            result = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()?.takeUnless { it.isDestroyed || it.isFinishing }
        }
        return result
    }
    private fun text(id: Int, vararg args: Any): String {
        var result: String? = null
        inst.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()
            result = activity?.getString(id, *args)
        }
        return checkNotNull(result)
    }
    private fun awaitBars(light: Boolean) {
        await("Expected actual History shell system-bar icons") {
            var accepted = false
            inst.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull()
                if (activity != null && !activity.isDestroyed && !activity.isFinishing) {
                    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    accepted = controller.isAppearanceLightStatusBars == light &&
                        controller.isAppearanceLightNavigationBars == light
                }
            }
            accepted
        }
    }
    private fun click(value: String) {
        await("Expected enabled control missing: $value") { device.findObject(By.text(value))?.isEnabled == true }
        checkNotNull(device.findObject(By.text(value))).click()
    }
    private fun top() {
        val x = device.displayWidth / 2
        repeat(4) { device.swipe(x, device.displayHeight / 3, x, device.displayHeight * 4 / 5, 20); SystemClock.sleep(100) }
    }
    private fun visible(value: String): UiObject2 {
        device.findObject(By.text(value))?.let { return it }
        top()
        val x = device.displayWidth / 2
        repeat(6) {
            device.findObject(By.text(value))?.let { return it }
            device.swipe(x, device.displayHeight * 4 / 5, x, device.displayHeight / 3, 20)
            SystemClock.sleep(200)
        }
        return device.wait(Until.findObject(By.text(value)), 10_000L) ?: error("Expected History label missing: $value")
    }
    private fun openHistory(ar: Boolean) {
        click(if (ar) "السجل" else "History")
        top()
        visible(text(R.string.history_title))
    }
    private fun historyScrollContainer(): UiObject2? =
        device.findObjects(By.scrollable(true))
            .filter { it.visibleBounds.width() > device.displayWidth / 2 }
            .maxByOrNull { it.visibleBounds.width().toLong() * it.visibleBounds.height() }

    private fun openAppearanceFromHistory(ar: Boolean, empty: Boolean) {
        val title = text(R.string.appearance_title)
        // The populated LazyColumn can be scrolled far below its header. Move its
        // actual accessibility scroll container toward the start, then require
        // the unique enabled control to be fully inside its visible viewport.
        val deadline = SystemClock.uptimeMillis() + 25_000
        var attempts = 0
        var opened = false
        while (SystemClock.uptimeMillis() < deadline && attempts < 12) {
            device.waitForIdle(1_000L)
            val viewport = historyScrollContainer()
            val controls = device.findObjects(By.text(title)).filter { it.isEnabled }
            val target = controls.singleOrNull()
            // An empty list can fit entirely in the window and expose no
            // scroll action. Only allow that fallback with the actual empty
            // label present; populated History must expose its scroll viewport.
            val area = viewport?.visibleBounds ?: if (empty && device.hasObject(By.text(text(R.string.txt_no_records)))) {
                Rect(0, device.displayHeight / 12, device.displayWidth, device.displayHeight * 5 / 6)
            } else null
            if (area != null && target != null) {
                val bounds = target.visibleBounds
                val margin = 8
                if (bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.left >= area.left && bounds.right <= area.right &&
                    bounds.top >= area.top + margin && bounds.bottom <= area.bottom - margin) {
                    target.click()
                    opened = true
                    break
                }
            }
            checkNotNull(viewport) { "Actual History accessibility scroll container missing" }.scroll(Direction.UP, 0.8f)
            attempts++
        }
        check(opened) { "Unique enabled Appearance control never became fully visible in History" }
        val scope = text(R.string.appearance_partial_scope)
        val scopeMarker = if (ar) "قائمة السجل" else "History list"
        check(scope.contains(scopeMarker))
        val allChoices = listOf(R.string.appearance_dark, R.string.appearance_light, R.string.appearance_system)
        try {
            await("Actual Appearance dialog did not show localized scope and all choices") {
                device.hasObject(By.textContains(scope)) && allChoices.all { device.hasObject(By.text(text(it))) } &&
                    device.hasObject(By.text(text(R.string.btn_close)))
            }
        } catch (failure: IllegalStateException) {
            // Structural diagnostics only; no row, screenshot, or account data.
            marker("diagnostic_appearance_scope=${device.hasObject(By.textContains(scope))}" +
                "_scope_marker=${device.hasObject(By.textContains(scopeMarker))}" +
                "_choices=${allChoices.count { device.hasObject(By.text(text(it))) }}" +
                "_close=${device.hasObject(By.text(text(R.string.btn_close)))}")
            throw failure
        }
    }
    private fun appearance(ar: Boolean, choice: String, mode: ShelfPulseThemeMode, light: Boolean, empty: Boolean = false) {
        openAppearanceFromHistory(ar, empty)
        click(choice)
        await("History appearance preference not persisted") { storage.read() == mode }
        click(text(R.string.btn_close))
        await("Appearance dialog still visible") { !device.hasObject(By.text(if (ar) "حسب النظام" else "Follow system")) }
        awaitBars(light)
    }
    private fun near(pixel: Int, rgb: Int): Boolean = listOf(0,8,16).all { shift ->
        abs(((pixel shr shift) and 255) - ((rgb shr shift) and 255)) <= 3
    }

    /** Coarse actual rendered swatch near a real visible label, not full contrast measurement. */
    private fun swatchNear(value: String, expected: Int, expand: Int = 12, minimum: Int = 8) {
        visible(value)
        await("Expected rendered History swatch for $value") {
            val bounds = device.findObject(By.text(value))?.visibleBounds ?: return@await false
            val bitmap = inst.uiAutomation.takeScreenshot() ?: return@await false
            try {
                val area = Rect((bounds.left-expand).coerceAtLeast(0), (bounds.top-expand).coerceAtLeast(0),
                    (bounds.right+expand).coerceAtMost(bitmap.width), (bounds.bottom+expand).coerceAtMost(bitmap.height))
                var matches = 0
                for (y in area.top until area.bottom step 2) for (x in area.left until area.right step 2)
                    if (near(bitmap.getPixel(x,y), expected)) matches++
                matches >= minimum
            } finally { bitmap.recycle() }
        }
    }

    private fun counts(sessions: Long, records: Long) = runBlocking(Dispatchers.IO) {
        val dao = app.database.portableInventoryDao()
        check(dao.countRestoreSessions() == sessions && dao.countRestoreRecords() == records &&
            dao.countRestoreCatalog() == 0L && dao.countRestoreUncertainties() == 0L)
    }
    private fun assertNoNetworkOrSync() {
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val active = network.activeNetwork
        check(active == null || network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
        check(!app.appUpdater.autoCheckEnabled.value)
        val sync = SyncPreferences(app).readState()
        check(sync.issue == null && !sync.config.enabled)
    }
    private fun verifyRecord(id: Long) = runBlocking(Dispatchers.IO) {
        val saved = checkNotNull(app.repository.getSessionById(id))
        check(saved.shelfLocation == label && saved.productName == product && saved.operatorNotes == notes &&
            saved.totalCount == 6 && saved.frontFacings == 3 && saved.depthMultiplier == 2 &&
            saved.variance == -2 && saved.totalFinancialValue == 15.0 && saved.syncStatus == "LOCAL_ONLY" &&
            saved.photoPath == null && saved.syncConnectionId == null && saved.unresolvedSyncRecipients.isEmpty())
        check(app.repository.getRecordsForSession(id).size == 3)
    }

    private fun verifyVisibleCard(light: Boolean) {
        val surface = if (light) 0xFFFFFF else 0x1E293B
        val neutral = if (light) 0xE2E8F0 else 0x334155
        val count = if (light) 0xD1FAE5 else 0x064E3B
        val shortage = if (light) 0xFFE4E6 else 0x881337
        visible(text(R.string.lbl_sessions_count))
        visible(text(R.string.txt_units))
        visible(text(R.string.lbl_total_value))
        swatchNear(label, surface, expand = 20, minimum = 30)
        swatchNear(text(R.string.sync_status_local), neutral, minimum = 5)
        swatchNear(text(R.string.history_items_with_depth, 6, 3, 2), count, minimum = 5)
        visible(product)
        swatchNear(text(R.string.lbl_variance_shortage, -2), shortage, minimum = 5)
        visible(notes)
        visible(text(R.string.btn_export_share))
    }

    @Test fun actualBilingualHistoryListAndOwnedDarkDialog() {
        check(InstrumentationRegistry.getArguments().getString("historyAppearanceFixture") == "true")
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        assertNoNetworkOrSync()
        counts(0,0)
        check(storage.read() == ShelfPulseThemeMode.DARK)
        var ownedId: Long? = null
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("en") }
        val first = inst.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        try {
            await("Actual Activity not resumed") { resumed() === first }
            openHistory(false)
            awaitBars(false)
            swatchNear(text(R.string.txt_no_records), 0x0F172A, minimum = 30)
            marker("actual_english_dark_empty_history")
            appearance(false, "Light", ShelfPulseThemeMode.LIGHT, true, empty = true)
            visible(text(R.string.txt_no_records))
            swatchNear(text(R.string.txt_no_records), 0xF8FAFC, minimum = 30)
            swatchNear(text(R.string.txt_no_records), 0x475569, expand = 0, minimum = 3)
            counts(0,0)
            marker("actual_english_light_empty_history_semantic_ink")
            appearance(false, "Dark", ShelfPulseThemeMode.DARK, false, empty = true)
            val synthetic = InventorySession.fromFacings(
                shelfLocation = label, frontFacings = 3, depthMultiplier = 2, operatorNotes = notes,
                rawBoxCount = 3, mergedBoxCount = 3, barcode = "QA-HISTORY-ONLY",
                productName = product, expectedStock = 8, unitPrice = 2.5, syncStatus = "LOCAL_ONLY"
            )
            ownedId = runBlocking(Dispatchers.IO) {
                app.repository.saveSession(synthetic, List(3) { i ->
                    ShelfScanRecord(sessionId = 0L, x1 = i * 0.1f, y1 = 0.1f, x2 = i * 0.1f + 0.08f,
                        y2 = 0.2f, confidence = 1f, classId = 0, isManual = true)
                })
            }
            val id = checkNotNull(ownedId)
            counts(1,3)
            verifyRecord(id)
            verifyVisibleCard(light = false)
            marker("actual_english_dark_synthetic_card_status_summary")
            appearance(false, "Light", ShelfPulseThemeMode.LIGHT, true)
            verifyVisibleCard(light = true)
            verifyRecord(id)
            marker("actual_english_light_history_semantic_swatches")
            // Open an owned, non-mutating export-format sheet only. Never choose a format or share.
            visible(text(R.string.btn_export_share)).click()
            swatchNear(text(R.string.sheet_export_title), 0x0F172A, expand = 16, minimum = 30)
            device.pressBack()
            await("Legacy export sheet did not close") { !device.hasObject(By.text(text(R.string.sheet_export_title))) }
            verifyRecord(id)
            marker("actual_history_owned_export_dialog_keeps_dark_scope")
            inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("ar") }
            await("Arabic navigation missing") { device.hasObject(By.text("السجل")) }
            openHistory(true)
            awaitBars(true)
            verifyVisibleCard(light = true)
            marker("actual_arabic_light_history_semantic_swatches")
            appearance(true, "داكن", ShelfPulseThemeMode.DARK, false)
            verifyVisibleCard(light = false)
            verifyRecord(id)
            assertNoNetworkOrSync()
            counts(1,3)
            marker("actual_arabic_dark_history_same_local_record")
        } finally {
            resumed()?.let { activity -> inst.runOnMainSync { activity.finish() } }
            ownedId?.let { id ->
                runBlocking(Dispatchers.IO) {
                    val row = checkNotNull(app.repository.getSessionById(id))
                    check(row.shelfLocation == label && row.operatorNotes == notes &&
                        row.syncStatus == "LOCAL_ONLY" && row.photoPath == null)
                    check(app.repository.deleteSession(id) == SessionDeletionOutcome.DELETED)
                }
            }
            counts(0,0)
        }
        marker("actual_owned_synthetic_row_cleanup_no_sync_or_export")
    }
}
