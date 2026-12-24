package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.LocaleList
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.HistoryViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Real app accessibility probe; run only on the disposable, offline API-35 emulator. */
@RunWith(AndroidJUnit4::class)
class HistoryLargeFontFixtureTest {
    @Test fun backupAndExistingSessionRemainReachable() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(android.os.Build.VERSION.SDK_INT >= 33)
        check(!SyncPreferences(app).readState().config.enabled)
        val orientation = InstrumentationRegistry.getArguments().getString("historyOrientation")
        check(orientation == "portrait" || orientation == "landscape")
        val port = app.database.portableInventoryDao()
        val dao = app.database.inventoryDao()
        val device = UiDevice.getInstance(instrumentation)
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val original = localeManager.applicationLocales
        val failures = mutableListOf<String>()

        fun visible(node: UiObject2?) = node != null && !node.visibleBounds.isEmpty
        fun scroll(direction: Direction): Boolean {
            val viewport = device.findObjects(By.scrollable(true).pkg(app.packageName))
                .filter { visible(it) && it.visibleBounds.height() >= 32 }
                .maxByOrNull { it.visibleBounds.width() * it.visibleBounds.height() }
            return viewport?.scroll(direction, 0.8f) ?: false
        }
        fun findVisible(label: String, direction: Direction): UiObject2? {
            repeat(6) {
                val node = device.wait(Until.findObject(By.text(label).pkg(app.packageName)), 900)
                if (visible(node)) return node
                if (!scroll(direction)) {
                    // The final scroll can report false after reaching an edge.
                    val last = device.wait(Until.findObject(By.text(label).pkg(app.packageName)), 900)
                    return last?.takeIf { visible(it) }
                }
            }
            return null
        }
        fun click(node: UiObject2?): Boolean {
            var action = node
            while (action != null && !action.isClickable) action = action.parent
            if (!visible(action) || action?.isEnabled != true) return false
            requireNotNull(action).click()
            return true
        }

        try {
            // Shell settings alone did not produce landscape on the prior run.
            // Freeze through the instrumentation API as well as explicitly
            // requesting the app window orientation after Activity launch.
            if (orientation == "portrait") device.setOrientationNatural()
            else device.setOrientationLeft()
            for (language in listOf("en", "ar")) {
                check(port.countRestoreSessions() == 0L)
                val locales = LocaleList.forLanguageTags(language)
                localeManager.applicationLocales = locales
                val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                    setLocales(locales)
                })
                val marker = "QA shelf $language"
                val id = dao.insertSession(InventorySessionEntity(
                    timestamp = 42, shelfLocation = marker, totalCount = 3,
                    operatorNotes = "Synthetic only", mode = "SNAP_AND_VERIFY", syncStatus = "HELD"
                ))
                check(id > 0)
                var activity: MainActivity? = null
                try {
                    val opened = instrumentation.startActivitySync(
                        Intent(app, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    ) as MainActivity
                    activity = opened
                    lateinit var actual: Configuration
                    var windowWidth = 0
                    var windowHeight = 0
                    lateinit var owner: HistoryViewModel
                    instrumentation.runOnMainSync {
                        opened.requestedOrientation = if (orientation == "portrait")
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }

                    fun validWindow(): Boolean {
                        val matching = if (orientation == "portrait")
                            actual.orientation == Configuration.ORIENTATION_PORTRAIT &&
                                actual.screenWidthDp in 270..350 && windowWidth < windowHeight
                        else actual.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                            actual.screenHeightDp in 200..350 && windowWidth > windowHeight
                        return matching && windowWidth > 0 && windowHeight > 0 &&
                            kotlin.math.abs(actual.fontScale - 2f) < 0.01f &&
                            actual.locales[0].language == language
                    }
                    // Orientation/configuration propagation is asynchronous.
                    // Read actual resources and laid-out window on the main
                    // thread rather than assuming a settings write succeeded.
                    var matched = false
                    for (attempt in 0 until 50) {
                        instrumentation.runOnMainSync {
                            check(!opened.isDestroyed && !opened.isFinishing)
                            actual = Configuration(opened.resources.configuration)
                            windowWidth = opened.window.decorView.width
                            windowHeight = opened.window.decorView.height
                        }
                        if (validWindow()) {
                            matched = true
                            break
                        }
                        delay(200)
                    }
                    android.util.Log.i("ShelfPulseHistoryQA",
                        "history_config_${language}_${orientation} font=${actual.fontScale} width=${actual.screenWidthDp} height=${actual.screenHeightDp} actualOrientation=${actual.orientation} window=${windowWidth}x${windowHeight} matched=$matched")
                    check(matched) { "Requested orientation/font/window configuration was not observed; no layout conclusion ($language/$orientation)" }
                    instrumentation.runOnMainSync {
                        owner = ViewModelProvider(opened)[HistoryViewModel::class.java]
                    }

                    val historyLabel = localized.getString(R.string.tab_history)
                    val historyTab = device.wait(Until.findObject(
                        By.desc(historyLabel).pkg(app.packageName)), 8_000)
                        ?: device.wait(Until.findObject(By.text(historyLabel).pkg(app.packageName)), 2_000)
                    check(click(historyTab)) { "History navigation unavailable ($language/$orientation)" }
                    withTimeout(8_000) { owner.sessions.first { rows -> rows.any { it.id == id } } }
                    instrumentation.waitForIdleSync()
                    val backupLabel = localized.getString(R.string.backup_title)
                    // A scrollable History can legitimately require a gesture before
                    // exposing the backup action on a constrained display.
                    val backup = findVisible(backupLabel, Direction.DOWN)
                    val backupReachable = click(backup)
                    val dialogOpened = if (backupReachable) {
                        // A dialog-specific localized action proves real navigation,
                        // not merely an accessibility node with nonempty bounds.
                        val openedDialog = device.wait(Until.hasObject(
                            By.text(localized.getString(R.string.backup_close)).pkg(app.packageName)), 5_000) ||
                            device.wait(Until.hasObject(
                                By.text(localized.getString(R.string.backup_open_archive)).pkg(app.packageName)), 2_000)
                        if (openedDialog) check(device.pressBack())
                        openedDialog
                    } else false
                    val rowReachable = visible(findVisible(marker, Direction.DOWN))
                    android.util.Log.i("ShelfPulseHistoryQA",
                        "history_accessibility_${language}_${orientation}_backup=${backupReachable}_dialog=${dialogOpened}_row=${rowReachable}")
                    if (!backupReachable || !dialogOpened || !rowReachable) {
                        failures += "$language/$orientation backup=$backupReachable dialog=$dialogOpened row=$rowReachable"
                    }
                    check(dao.getSessionById(id)?.shelfLocation == marker)
                    check(dao.getPendingSyncSessions().isEmpty())
                } finally {
                    activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
                    // Clean up only the synthetic row whose identity was explicitly seeded.
                    if (dao.getSessionById(id)?.shelfLocation == marker) dao.deleteSession(id)
                }
                check(port.countRestoreSessions() == 0L)
            }
        } finally {
            localeManager.applicationLocales = original
            device.unfreezeRotation()
        }
        check(failures.isEmpty()) { failures.joinToString("; ") }
    }
}
