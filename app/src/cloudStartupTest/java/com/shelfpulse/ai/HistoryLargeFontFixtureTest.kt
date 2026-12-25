package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.LocaleList
import android.view.WindowInsets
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

        fun actionFor(node: UiObject2?): UiObject2? {
            var action = node
            while (action != null && !action.isClickable) action = action.parent
            return action?.takeIf { visible(it) && it.isEnabled }
        }
        fun click(node: UiObject2?): Boolean {
            val action = actionFor(node) ?: return false
            action.click()
            return true
        }

        // Match all current nodes; a clipped duplicate must not hide a
        // reachable control. No arbitrary screen taps or raw UI dumps.
        fun currentTarget(label: String, requireAction: Boolean): UiObject2? =
            device.findObjects(By.text(label).pkg(app.packageName))
                .firstOrNull { visible(it) && (!requireAction || actionFor(it) != null) }

        fun viewport(): UiObject2? =
            device.findObjects(By.scrollable(true).pkg(app.packageName))
                .filter { visible(it) && it.visibleBounds.height() >= 32 && it.visibleBounds.width() >= 32 }
                .maxByOrNull { it.visibleBounds.width() * it.visibleBounds.height() }

        fun diagnostic(stage: String, label: String, attempt: Int) {
            val nodes = device.findObjects(By.text(label).pkg(app.packageName))
            val scrollBounds = device.findObjects(By.scrollable(true).pkg(app.packageName))
                .filter { visible(it) }.take(6).joinToString(";") {
                    val b = it.visibleBounds
                    "${it.className}:${b.left},${b.top},${b.right},${b.bottom}"
                }
            android.util.Log.i("ShelfPulseHistoryQA",
                "history_probe stage=$stage attempt=$attempt matches=${nodes.size} visible=${nodes.count { visible(it) }} actionable=${nodes.count { visible(it) && actionFor(it) != null }} scrollBounds=$scrollBounds")
        }

        suspend fun findVisible(label: String, stage: String, direction: Direction,
                                requireAction: Boolean = false,
                                historyBounds: (() -> Rect?)? = null): UiObject2? {
            repeat(6) { attempt ->
                device.wait(Until.hasObject(By.text(label).pkg(app.packageName)), 500)
                currentTarget(label, requireAction)?.let { return it }
                diagnostic(stage, label, attempt)
                val scrollable = viewport()
                // UiObject2.scroll may return false when the gesture has
                // moved to an edge. Re-query first and never stop solely
                // because its boolean is false.
                val movedMore = scrollable?.scroll(direction, 0.75f) ?: false
                delay(300)
                currentTarget(label, requireAction)?.let { return it }
                if (!movedMore) {
                    val semantic = viewport()?.visibleBounds?.takeIf { it.height() >= 48 }
                    // If semantics provides no usable viewport, only History
                    // may fall back to measured Activity content above the
                    // observed bottom navigation. Never swipe blindly in a modal.
                    val b = semantic ?: historyBounds?.invoke()
                    if (b != null && b.height() >= 48 && b.width() >= 32) {
                        android.util.Log.i("ShelfPulseHistoryQA",
                            "history_swipe stage=$stage attempt=$attempt semantic=${semantic != null} bounds=${b.left},${b.top},${b.right},${b.bottom}")
                        val x = b.centerX()
                        val top = b.top + b.height() / 5
                        val bottom = b.bottom - b.height() / 5
                        if (direction == Direction.DOWN) device.swipe(x, bottom, x, top, 25)
                        else device.swipe(x, top, x, bottom, 25)
                        delay(300)
                        currentTarget(label, requireAction)?.let { return it }
                    }
                }
            }
            diagnostic(stage, label, 6)
            return currentTarget(label, requireAction)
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
                    fun historyNav(): UiObject2? {
                        val matches = device.findObjects(By.desc(historyLabel).pkg(app.packageName)) +
                            device.findObjects(By.text(historyLabel).pkg(app.packageName))
                        return matches.mapNotNull { actionFor(it) }.firstOrNull()
                    }
                    device.wait(Until.hasObject(By.desc(historyLabel).pkg(app.packageName)), 8_000)
                    check(click(historyNav())) { "History navigation unavailable ($language/$orientation)" }
                    withTimeout(8_000) { owner.sessions.first { rows -> rows.any { it.id == id } } }
                    val titleLabel = localized.getString(R.string.history_title)
                    val retentionLabel = localized.getString(R.string.inventory_local_retention)
                    var navSelected = false
                    var contentVisible = false
                    for (attempt in 0 until 16) {
                        navSelected = historyNav()?.isSelected == true
                        contentVisible = currentTarget(titleLabel, false) != null ||
                            currentTarget(retentionLabel, false) != null
                        if (navSelected || contentVisible) break
                        delay(300)
                    }
                    android.util.Log.i("ShelfPulseHistoryQA",
                        "history_selected_${language}_${orientation} navSelected=$navSelected contentVisible=$contentVisible scrollable=${viewport() != null}")
                    check(navSelected || (contentVisible && viewport() != null)) {
                        "History selection could not be verified ($language/$orientation)"
                    }
                    // Scope fallback strictly to the real Activity content
                    // above a freshly observed bottom navigation item, within
                    // system-bar insets. Require sensible measured geometry.
                    fun historyBounds(): Rect? {
                        val nav = historyNav()?.visibleBounds ?: return null
                        var usable: Rect? = null
                        instrumentation.runOnMainSync {
                            val decor = opened.window.decorView
                            val insets = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())
                            if (insets != null && decor.width > 0 && decor.height > 0) {
                                val pos = IntArray(2)
                                decor.getLocationOnScreen(pos)
                                val bottom = pos[1] + decor.height - insets.bottom
                                val top = pos[1] + insets.top
                                val left = pos[0] + insets.left
                                val right = pos[0] + decor.width - insets.right
                                if (nav.top > top + 48 && nav.bottom >= bottom - 48 &&
                                    nav.bottom <= pos[1] + decor.height &&
                                    nav.right > left && nav.left < right) {
                                    usable = Rect(left, top, right, minOf(nav.top, bottom))
                                }
                            }
                        }
                        return usable
                    }
                    instrumentation.waitForIdleSync()
                    val backupLabel = localized.getString(R.string.backup_title)
                    // A scrollable History can legitimately require a gesture before
                    // exposing the backup action on a constrained display.
                    val backup = findVisible(backupLabel, "${language}_${orientation}_backup", Direction.DOWN, true, ::historyBounds)
                    val backupReachable = click(backup)
                    val closeLabel = localized.getString(R.string.backup_close)
                    val openLabel = localized.getString(R.string.backup_open_archive)
                    val closeSelector = By.text(closeLabel).pkg(app.packageName)
                    val openSelector = By.text(openLabel).pkg(app.packageName)
                    val dialogOpened = backupReachable &&
                        (device.wait(Until.hasObject(closeSelector), 5_000) ||
                         device.wait(Until.hasObject(openSelector), 2_000))
                    // Use the actual localized dialog Close control, not a
                    // Back-key return value. Dismissal must be observed.
                    val dialogClosed = if (dialogOpened) {
                        val close = findVisible(closeLabel, "${language}_${orientation}_close", Direction.DOWN, true)
                        click(close) && device.wait(Until.gone(closeSelector), 4_000) &&
                            device.wait(Until.gone(openSelector), 4_000)
                    } else false
                    android.util.Log.i("ShelfPulseHistoryQA",
                        "history_dialog_${language}_${orientation}_opened=${dialogOpened}_closed=${dialogClosed}")
                    // Never pretend to reach the underlying History row while
                    // an opened modal still covers it.
                    val rowReachable = (!dialogOpened || dialogClosed) &&
                        visible(findVisible(marker, "${language}_${orientation}_row", Direction.DOWN, historyBounds = ::historyBounds))
                    android.util.Log.i("ShelfPulseHistoryQA",
                        "history_accessibility_${language}_${orientation}_backup=${backupReachable}_dialog=${dialogOpened}_row=${rowReachable}")
                    if (!backupReachable || !dialogOpened || !dialogClosed || !rowReachable) {
                        failures += "$language/$orientation backup=$backupReachable dialog=$dialogOpened closed=$dialogClosed row=$rowReachable"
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
