package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Real scan navigation and localized Video controls on an isolated offline API-35 emulator. */
@RunWith(AndroidJUnit4::class)
class VideoAccessibilityFixtureTest {
    @Test fun videoControlsAreReachableAndLocalized() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(android.os.Build.VERSION.SDK_INT >= 33)
        check(!SyncPreferences(app).readState().config.enabled)
        val args = InstrumentationRegistry.getArguments()
        val language = checkNotNull(args.getString("videoLocale"))
        val profile = checkNotNull(args.getString("videoProfile"))
        check(language in listOf("en", "ar"))
        check(profile in listOf("normal", "largePortrait", "largeLandscape"))
        val landscape = profile == "largeLandscape"
        val expectedFont = if (profile == "normal") 1f else 2f
        val device = UiDevice.getInstance(inst)
        val locales = LocaleList.forLanguageTags(language)
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val original = localeManager.applicationLocales
        val dao = app.database.inventoryDao()
        val port = app.database.portableInventoryDao()
        check(port.countRestoreSessions() == 0L)
        val failures = mutableListOf<String>()
        var activity: MainActivity? = null
        try {
            localeManager.applicationLocales = locales
            val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(locales) })
            val clip = File(app.cacheDir, "synthetic-short.mp4")
            check(clip.length() > 0) { "Missing pinned synthetic clip" }
            if (landscape) device.setOrientationLeft() else device.setOrientationNatural()
            val opened = inst.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = opened
            inst.runOnMainSync {
                opened.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            fun await(ms: Long, predicate: () -> Boolean): Boolean {
                val deadline = SystemClock.uptimeMillis() + ms
                do {
                    if (predicate()) return true
                    SystemClock.sleep(150)
                } while (SystemClock.uptimeMillis() < deadline)
                return false
            }
            fun visible(node: UiObject2?) = node != null && !node.visibleBounds.isEmpty
            fun actionable(node: UiObject2?): UiObject2? {
                var current = node
                while (current != null && !current.isClickable) current = current.parent
                return current?.takeIf { visible(it) && it.isEnabled }
            }
            fun targets(resource: Int): List<UiObject2> {
                val label = localized.getString(resource)
                return device.findObjects(By.text(label).pkg(app.packageName)) +
                    device.findObjects(By.desc(label).pkg(app.packageName))
            }
            fun control(resource: Int): UiObject2? =
                targets(resource).mapNotNull(::actionable).firstOrNull()
            fun tap(resource: Int, timeoutMs: Long = 8_000, scrollIfNeeded: Boolean = false): Boolean {
                val attempts = if (scrollIfNeeded) 4 else 1
                repeat(attempts) { attempt ->
                    if (await(timeoutMs / attempts) { control(resource) != null }) {
                        val target = control(resource) ?: return false
                        target.click()
                        return true
                    }
                    if (attempt + 1 < attempts) {
                        val scroll = device.findObjects(By.scrollable(true).pkg(app.packageName))
                            .firstOrNull(::visible) ?: return false
                        scroll.scroll(Direction.DOWN, 0.8f)
                    }
                }
                return false
            }
            fun log(stage: String, passed: Boolean) {
                Log.i("ShelfPulseVideoQA", "video_${language}_${profile}_${stage}=${passed}")
                if (!passed) failures += stage
            }
            lateinit var config: Configuration
            var width = 0
            var height = 0
            val configValid = await(15_000) {
                inst.runOnMainSync {
                    config = Configuration(opened.resources.configuration)
                    width = opened.window.decorView.width
                    height = opened.window.decorView.height
                }
                val shape = if (landscape) config.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                    width > height && config.screenHeightDp in 200..350
                else config.orientation == Configuration.ORIENTATION_PORTRAIT && width < height &&
                    (if (profile == "normal") config.screenWidthDp in 400..520 else config.screenWidthDp in 270..350)
                shape && config.locales[0].language == language &&
                    kotlin.math.abs(config.fontScale - expectedFont) < 0.01f
            }
            Log.i("ShelfPulseVideoQA", "video_config_${language}_${profile} font=${config.fontScale} dp=${config.screenWidthDp}x${config.screenHeightDp} window=${width}x${height} matched=$configValid")
            check(configValid) { "Actual requested configuration not observed" }
            check(await(45_000) { app.nativeEngine.modelReady.value }) { "Model startup not verified" }
            lateinit var video: VideoAuditViewModel
            inst.runOnMainSync { video = ViewModelProvider(opened)[VideoAuditViewModel::class.java] }
            val selected = tap(R.string.tab_video_audit) && await(8_000) {
                targets(R.string.tab_video_audit).any { node ->
                    var cursor: UiObject2? = node
                    var found = false
                    while (cursor != null) {
                        if (cursor.isSelected) { found = true; break }
                        cursor = cursor.parent
                    }
                    found
                } || targets(R.string.video_audit_title).any(::visible)
            }
            log("selected", selected)
            check(selected) { "Video tab not selectable" }

            // Verify live Android picker launch and cancellation, without selecting content.
            val pickerStarted = tap(R.string.btn_import_video, scrollIfNeeded = true) &&
                await(8_000) {
                    val pkg = device.currentPackageName ?: ""
                    pkg != app.packageName && (pkg.contains("providers.media") || pkg.contains("documentsui") ||
                        pkg.contains("photopicker"))
                }
            log("empty_import_picker", pickerStarted)
            if (pickerStarted) {
                device.pressBack()
                log("picker_cancel", await(8_000) {
                    device.currentPackageName == app.packageName && video.uiState.value.videoUri == null &&
                        control(R.string.btn_import_video) != null
                })
            }
            check(device.currentPackageName == app.packageName) { "Picker not dismissed; no underlying UI conclusion" }

            // Independently prepare known synthetic local media and one synthetic SKU on the
            // actual Activity owner. Do not invoke inference, write catalog, or save inventory.
            inst.runOnMainSync { video.setVideoUri(app, Uri.fromFile(clip)) }
            check(await(15_000) { video.uiState.value.canStart }) { "Pinned clip metadata did not load" }
            inst.runOnMainSync { video.linkSku("900000000001", "QA SKU", "QA brand", 2, 1.25) }
            check(video.uiState.value.linkedBarcode == "900000000001")
            val expectedClear = localized.getString(R.string.scan_clear_linked_sku)
            fun clearControl(): UiObject2? = device.findObjects(By.desc(expectedClear).pkg(app.packageName))
                .filter(::visible).mapNotNull(::actionable).firstOrNull()
            val nodeFound = await(8_000) { clearControl() != null }
            val legacy = device.findObjects(By.desc("Clear").pkg(app.packageName)).any(::visible)
            Log.i("ShelfPulseVideoQA", "video_clear_label_${language}_${profile} localized=${nodeFound} legacy=${legacy}")
            log("localized_clear", nodeFound && !legacy)
            val clearTarget = clearControl()
            // Density is fixed at 160 dpi by this isolated workflow. Reject an
            // ancestor card masquerading as the close button.
            val touchTarget = clearTarget?.visibleBounds?.let { it.width() in 48..96 && it.height() in 48..96 } == true
            log("clear_touch_target", touchTarget)
            // Click only the explicitly localized close control.
            if (touchTarget) clearTarget?.click()
            val cleared = touchTarget && await(5_000) {
                val state = video.uiState.value
                state.linkedBarcode == null && state.linkedProductName == null &&
                    state.linkedBrand == null && state.linkedExpectedStock == null &&
                    state.linkedUnitPrice == null
            }
            log("clear_action", cleared)
            // The responsive panel may scroll, but the Start control must
            // remain reachable with an actual user scroll and no audit start.
            val startReachable = (0..3).any { attempt ->
                if (await(1_500) { control(R.string.btn_start_audit) != null }) true
                else {
                    if (attempt < 3) device.findObjects(By.scrollable(true).pkg(app.packageName))
                        .firstOrNull(::visible)?.scroll(Direction.DOWN, 0.8f)
                    false
                }
            }
            log("loaded_start_reachable", startReachable)
            log("no_new_inventory", port.countRestoreSessions() == 0L && dao.getPendingSyncSessions().isEmpty())
            check(failures.isEmpty()) { "Video accessibility failures ($language/$profile): ${failures.joinToString()}; expected resource=$expectedClear" }
        } finally {
            activity?.let { owner -> inst.runOnMainSync { owner.finish() } }
            localeManager.applicationLocales = original
            device.unfreezeRotation()
        }
    }
}
