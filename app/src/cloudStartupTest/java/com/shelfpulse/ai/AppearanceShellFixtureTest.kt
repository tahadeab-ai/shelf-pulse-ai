package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Actual disposable API35/x86 app UI only; no model inference, photo, sync or inventory save. */
@RunWith(AndroidJUnit4::class)
class AppearanceShellFixtureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as ShelfPulseApplication
    private val device = UiDevice.getInstance(inst)
    private val storage = ShelfPulseThemeStorage(app)

    private fun verifyFixture() {
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val active = network.activeNetwork
        check(active == null || network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
        check(!app.appUpdater.autoCheckEnabled.value)
        assertInventoryEmpty()
    }
    private fun assertInventoryEmpty() = runBlocking(Dispatchers.IO) {
        val dao = app.database.portableInventoryDao()
        check(dao.countRestoreSessions() == 0L && dao.countRestoreRecords() == 0L &&
            dao.countRestoreCatalog() == 0L && dao.countRestoreUncertainties() == 0L)
    }

    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("appearance_shell_fixture", value) })
    private fun waitUntil(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error(label)
    }
    private fun resumed(): MainActivity? {
        var activity: MainActivity? = null
        inst.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()?.takeUnless { it.isDestroyed || it.isFinishing }
        }
        return activity
    }
    private fun awaitBars(light: Boolean, systemDark: Boolean) {
        waitUntil("Expected actual shell system-bar icon contrast and system mode") {
            var accepted = false
            inst.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull()
                if (activity != null && !activity.isDestroyed && !activity.isFinishing) {
                    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                    accepted = dark == systemDark && controller.isAppearanceLightStatusBars == light &&
                        controller.isAppearanceLightNavigationBars == light
                }
            }
            accepted
        }
    }
    private fun clickText(text: String) {
        waitUntil("Expected enabled appearance control missing: $text") {
            device.findObject(By.text(text))?.isEnabled == true
        }
        checkNotNull(device.findObject(By.text(text))).click()
    }
    private fun openAppearance(ar: Boolean) {
        clickText(if (ar) "السجل" else "History")
        clickText(if (ar) "المظهر" else "Appearance")
        check(device.wait(Until.hasObject(By.textContains(if (ar) "تبقى شاشات المسح" else "remain dark")), 10_000L)) {
            "Partial-scope notice missing"
        }
    }
    private fun select(label: String, mode: ShelfPulseThemeMode) {
        clickText(label)
        waitUntil("Appearance preference did not persist") { storage.read() == mode }
    }
    private fun launch() {
        val activity = inst.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        waitUntil("Activity not actually resumed") { resumed() === activity }
    }
    private fun near(pixel: Int, rgb: Int): Boolean = listOf(0, 8, 16).all { shift ->
        abs(((pixel shr shift) and 255) - ((rgb shr shift) and 255)) <= 3
    }
    private fun statusBarHeight(): Int {
        var height = 0
        inst.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull()
            val insets = activity?.window?.decorView?.let { ViewCompat.getRootWindowInsets(it) }
            height = insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        }
        return height
    }
    private fun assertStatusSwatch(expected: Int) {
        // In the disposable emulator, sample the middle third of the actual
        // status inset (away from left clock and right status icons).
        waitUntil("Actual status-inset background does not match shell swatch") {
            val top = statusBarHeight()
            if (top < 12) return@waitUntil false
            val bitmap = inst.uiAutomation.takeScreenshot() ?: return@waitUntil false
            try {
                if (top >= bitmap.height / 4) return@waitUntil false
                var checked = 0
                var matches = 0
                for (y in maxOf(2, top / 4) until top - 2 step 2)
                    for (x in bitmap.width / 3 until bitmap.width * 2 / 3 step 4) {
                        checked++
                        if (near(bitmap.getPixel(x,y), expected)) matches++
                    }
                checked >= 20 && matches * 4 >= checked * 3
            } finally { bitmap.recycle() }
        }
    }
    private fun assertVisibleLightShellDarkHistory() {
        // A coarse swatch check of actual rendered pixels, not whole-screen
        // accessibility or calibrated phone/screenshot evidence.
        assertStatusSwatch(0xF8FAFC)
        val bitmap = requireNotNull(inst.uiAutomation.takeScreenshot())
        try {
            var darkBody = 0
            var lightNav = 0
            for (y in bitmap.height / 4 until bitmap.height * 3 / 4 step 8)
                for (x in 8 until bitmap.width - 8 step 8)
                    if (near(bitmap.getPixel(x,y), 0x0F172A)) darkBody++
            for (y in bitmap.height * 4 / 5 until bitmap.height * 19 / 20 step 4)
                for (x in 8 until bitmap.width - 8 step 4)
                    if (near(bitmap.getPixel(x,y), 0xF8FAFC)) lightNav++
            check(darkBody >= 50 && lightNav >= 50) { "Expected light shell and preserved dark History swatches" }
        } finally { bitmap.recycle() }
    }

    @Test fun selectEnglishArabicAndFollowSystem() {
        verifyFixture()
        check(InstrumentationRegistry.getArguments().getString("appearancePhase") == "select")
        check(storage.read() == ShelfPulseThemeMode.DARK)
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("en") }
        launch()
        awaitBars(light = false, systemDark = true)
        assertStatusSwatch(0x0F172A)
        marker("actual_dark_default_legacy_shell")
        openAppearance(ar = false)
        select("Light", ShelfPulseThemeMode.LIGHT)
        clickText("Close")
        awaitBars(light = true, systemDark = true)
        waitUntil("History did not return after light selection") {
            device.hasObject(By.text("Appearance")) && !device.hasObject(By.text("Follow system"))
        }
        assertVisibleLightShellDarkHistory()
        marker("actual_english_light_shell_legacy_history_persisted")
        val before = checkNotNull(resumed())
        inst.runOnMainSync { before.recreate() }
        waitUntil("Activity recreation did not complete") { resumed()?.let { it !== before && before.isDestroyed } == true }
        check(storage.read() == ShelfPulseThemeMode.LIGHT)
        awaitBars(light = true, systemDark = true)
        marker("actual_light_survives_activity_recreation")
        inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("ar") }
        waitUntil("Arabic navigation did not appear") { device.hasObject(By.text("السجل")) }
        openAppearance(ar = true)
        select("حسب النظام", ShelfPulseThemeMode.SYSTEM)
        clickText("إغلاق")
        waitUntil("Arabic appearance dialog did not close") { !device.hasObject(By.text("حسب النظام")) }
        awaitBars(light = false, systemDark = true)
        assertStatusSwatch(0x0F172A)
        marker("actual_arabic_system_dark")
        device.executeShellCommand("cmd uimode night no")
        awaitBars(light = true, systemDark = false)
        assertStatusSwatch(0xF8FAFC)
        check(storage.read() == ShelfPulseThemeMode.SYSTEM)
        assertInventoryEmpty()
        marker("actual_system_light_change_same_persisted_mode")
    }

    @Test fun persistedAfterProcessRestart() {
        verifyFixture()
        check(InstrumentationRegistry.getArguments().getString("appearancePhase") == "restart")
        check(storage.read() == ShelfPulseThemeMode.SYSTEM)
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        check(locale.applicationLocales.get(0)?.language == "ar")
        launch()
        awaitBars(light = true, systemDark = false)
        openAppearance(ar = true)
        check(device.hasObject(By.text("حسب النظام")))
        clickText("إغلاق")
        waitUntil("Restart appearance dialog did not close") { !device.hasObject(By.text("حسب النظام")) }
        awaitBars(light = true, systemDark = false)
        assertVisibleLightShellDarkHistory()
        assertInventoryEmpty()
        marker("actual_system_preference_and_arabic_persist_after_process_restart")
    }
}
