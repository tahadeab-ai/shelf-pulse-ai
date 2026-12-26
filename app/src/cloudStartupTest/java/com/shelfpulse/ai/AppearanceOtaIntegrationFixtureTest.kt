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
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import com.shelfpulse.ai.update.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Integrated appearance/OTA smoke: actual offline disposable UI, no gallery or model inference. */
@RunWith(AndroidJUnit4::class)
class AppearanceOtaIntegrationFixtureTest {
    @Test fun appearanceAndIdleUpdaterRemainCompatible(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        check(info.longVersionCode == 14L && info.versionName == "2.5.0")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        val appearance = requireNotNull(InstrumentationRegistry.getArguments().getString("appearance"))
        check(language in setOf("en", "ar") && appearance in setOf("dark", "light"))
        val desired = if (appearance == "light") ShelfPulseThemeMode.LIGHT else ShelfPulseThemeMode.DARK
        val storage = ShelfPulseThemeStorage(app)
        check(storage.read() == ShelfPulseThemeMode.DARK)
        val device = UiDevice.getInstance(instrumentation)
        check(device.displayWidth == 480 && device.displayHeight == 800)
        val locales = LocaleList.forLanguageTags(language)
        val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(locales) })
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        suspend fun await(phase: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
            try { withTimeout(timeoutMs) { while (!predicate()) delay(50) } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("Appearance/OTA precondition failed: $phase ($language/$appearance)", failure)
            }
        }
        val portable = app.database.portableInventoryDao()
        suspend fun inventoryEmpty() {
            check(portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
                portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L)
        }
        fun updaterIdle(): Boolean = !app.appUpdater.autoCheckEnabled.value &&
            app.appUpdater.state.value.phase == AppUpdater.Phase.IDLE
        fun marker(value: String) = instrumentation.sendStatus(2, Bundle().apply {
            putString("appearance_ota_fixture", "$language-$appearance:$value")
        })
        await("offline") { offline() }
        inventoryEmpty()
        check(updaterIdle())
        val sync = SyncPreferences(app).readState()
        check(sync.issue == null && !sync.config.enabled)
        fun label(id: Int) = localized.getString(id)
        fun nodes(id: Int): List<UiObject2> = device.findObjects(By.text(label(id)).pkg(app.packageName)) +
            device.findObjects(By.desc(label(id)).pkg(app.packageName))
        fun visible(id: Int): Boolean = nodes(id).any { !it.visibleBounds.isEmpty }
        fun navSelected(id: Int): Boolean = nodes(id).any { node ->
            var candidate: UiObject2? = node
            var selected = false
            while (candidate != null) {
                if (candidate.isSelected && !candidate.visibleBounds.isEmpty) { selected = true; break }
                candidate = candidate.parent
            }
            selected
        }
        fun swipe(up: Boolean) {
            val x = device.displayWidth / 2
            val bottom = device.displayHeight * 66 / 100
            val top = device.displayHeight * 38 / 100
            check(device.swipe(x, if (up) bottom else top, x, if (up) top else bottom, 18))
            SystemClock.sleep(200)
        }
        fun click(id: Int) {
            repeat(10) { attempt ->
                for (node in nodes(id).filter { !it.visibleBounds.isEmpty && it.isEnabled }) {
                    var target: UiObject2? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) {
                        target.click()
                        return
                    }
                }
                swipe(attempt < 5)
            }
            error("Gallery actual action unavailable: resource=$id ($language)")
        }
        suspend fun selectTab(id: Int) {
            check(id in setOf(R.string.tab_snap_verify, R.string.tab_video_audit, R.string.tab_live_scan, R.string.tab_history))
            if (navSelected(id)) return
            var tapped = false
            await("visible navigation item $id") {
                val visible = nodes(id).filter { !it.visibleBounds.isEmpty && it.isEnabled }
                for (node in visible) {
                    var target: UiObject2? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) {
                        target.click()
                        tapped = true
                        break
                    }
                }
                if (!tapped && visible.isNotEmpty()) { visible.first().click(); tapped = true }
                tapped
            }
            await("selected navigation item $id", 15_000) { navSelected(id) }
        }


        // Apply locale before launching real Activity, so no pending locale
        // recreation can replace a captured screen. Workflow pins system night.
        instrumentation.runOnMainSync { localeManager.applicationLocales = locales }
        check(localeManager.applicationLocales.get(0)?.language == language)
        val host = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        fun hostReady(): Boolean {
            var ready = false
            instrumentation.runOnMainSync {
                val config = host.resources.configuration
                ready = !host.isDestroyed && host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    config.locales.get(0).language == language &&
                    (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES &&
                    config.fontScale == 1.0f && config.orientation == Configuration.ORIENTATION_PORTRAIT &&
                    config.layoutDirection == (if (language == "ar") android.view.View.LAYOUT_DIRECTION_RTL
                        else android.view.View.LAYOUT_DIRECTION_LTR)
            }
            return ready && device.currentPackageName == app.packageName && offline()
        }
        fun selectedThemeReady(): Boolean {
            var barsMatch = false
            instrumentation.runOnMainSync {
                val bars = WindowCompat.getInsetsController(host.window, host.window.decorView)
                barsMatch = bars.isAppearanceLightStatusBars == (appearance == "light") &&
                    bars.isAppearanceLightNavigationBars == (appearance == "light")
            }
            return storage.read() == desired && barsMatch
        }

        try {
            await("actual localized host") { hostReady() }
            selectTab(R.string.tab_history)
            click(R.string.appearance_title)
            await("partial scope notice") { visible(R.string.appearance_partial_scope) }
            if (appearance == "light") click(R.string.appearance_light)
            await("persisted actual appearance and system bars") { selectedThemeReady() && hostReady() }
            click(R.string.btn_close)
            await("History returned") { navSelected(R.string.tab_history) && visible(R.string.history_title) && !visible(R.string.appearance_system) }
            check(updaterIdle())
            marker("actual_localized_history_and_appearance")
            click(R.string.ota_title)
            await("actual idle updater modal") { visible(R.string.ota_title) && visible(R.string.ota_description) && visible(R.string.ota_idle) }
            check(updaterIdle() && offline())
            marker("actual_idle_ota_auto_disabled")
            click(R.string.ota_close)
            await("updater dismissed and appearance retained") { !visible(R.string.ota_description) && navSelected(R.string.tab_history) && selectedThemeReady() && hostReady() }
            inventoryEmpty()
            check(updaterIdle() && offline())
            marker("actual_ota_dismiss_preserves_appearance_and_empty_inventory")
        } finally {
            instrumentation.runOnMainSync { if (!host.isDestroyed) host.finish() }
        }
    }
}
