package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.LocaleList
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.regex.Pattern
import kotlin.math.abs

/** Actual system picker and NCNN, one prior pinned synthetic MP4; no inventory/ERP action. */
@RunWith(AndroidJUnit4::class)
class VideoAppearanceFixtureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as ShelfPulseApplication
    private val device = UiDevice.getInstance(inst)
    private val storage = ShelfPulseThemeStorage(app)
    private val imageName = "shelfpulse-synthetic-video-appearance-only.mp4"
    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("video_appearance_fixture", value) })
    private fun await(label: String, timeout: Long = 30_000, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeout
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
    private fun text(id: Int, vararg args: Any): String = checkNotNull(resumed()).getString(id, *args)
    private fun vm(): VideoAuditViewModel {
        var vm: VideoAuditViewModel? = null
        inst.runOnMainSync {
            val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
            vm = ViewModelProvider(host)[VideoAuditViewModel::class.java]
        }
        return checkNotNull(vm)
    }
    private fun noInventoryOrNetwork() {
        runBlocking(Dispatchers.IO) {
            val dao = app.database.portableInventoryDao()
            check(dao.countRestoreSessions() == 0L && dao.countRestoreRecords() == 0L &&
                dao.countRestoreCatalog() == 0L && dao.countRestoreUncertainties() == 0L)
        }
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val active = network.activeNetwork
        check(active == null || network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
        val sync = SyncPreferences(app).readState()
        check(sync.issue == null && !sync.config.enabled && !app.appUpdater.autoCheckEnabled.value)
    }
    private fun click(id: Int) {
        val value = text(id)
        val target = if (id == R.string.tab_history || id == R.string.tab_video_audit ||
            id == R.string.appearance_title || id == R.string.appearance_dark || id == R.string.appearance_light ||
            id == R.string.btn_close || id == R.string.btn_cancel) {
            requireNotNull(device.wait(Until.findObject(By.text(value)),15_000))
        } else visible(value)
        check(target.isEnabled)
        target.click()
    }
    private fun selectAppearance(mode: ShelfPulseThemeMode) {
        click(R.string.tab_history)
        click(R.string.appearance_title)
        check(device.wait(Until.hasObject(By.textContains(text(R.string.appearance_partial_scope))), 10_000))
        click(if (mode == ShelfPulseThemeMode.DARK) R.string.appearance_dark else R.string.appearance_light)
        await("Appearance not persisted") { storage.read() == mode }
        click(R.string.btn_close)
        await("Appearance dialog not closed") { !device.hasObject(By.text(text(R.string.appearance_system))) }
        click(R.string.tab_video_audit)
        await("Actual completed Video review not shown after navigation") { device.hasObject(By.text(text(R.string.btn_save_session))) }
    }
    private fun checkBars(light: Boolean) {
        await("Actual selected shell icon contrast") {
            var match = false
            inst.runOnMainSync {
                val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull()
                if (host != null) {
                    val controller = WindowCompat.getInsetsController(host.window, host.window.decorView)
                    match = controller.isAppearanceLightNavigationBars == light &&
                        controller.isAppearanceLightStatusBars == light
                }
            }
            match
        }
    }
    private fun near(pixel: Int, rgb: Int): Boolean = listOf(0,8,16).all { shift ->
        abs(((pixel shr shift) and 255) - ((rgb shr shift) and 255)) <= 3
    }
    private fun visible(value: String): androidx.test.uiautomator.UiObject2 {
        device.findObject(By.text(value))?.let { if (!it.visibleBounds.isEmpty) return it }
        fun panel() = device.findObjects(By.scrollable(true)).maxByOrNull { it.visibleBounds.height() }
        for (direction in listOf(Direction.UP, Direction.DOWN)) repeat(8) {
            device.waitForIdle(500)
            device.findObject(By.text(value))?.let { if (!it.visibleBounds.isEmpty) return it }
            panel()?.scroll(direction,0.7f)
        }
        return requireNotNull(device.wait(Until.findObject(By.text(value)),10_000)) { "Actual Video label missing" }
    }
    private fun labelBounds(id: Int): Rect = visible(text(id)).visibleBounds
    private fun swatch(id: Int, rgb: Int, expand: Int = 10, minimum: Int = 10) {
        await("Rendered result swatch missing for ${text(id)}") {
            val bounds = labelBounds(id)
            val screenshot = inst.uiAutomation.takeScreenshot() ?: return@await false
            try {
                val region = Rect((bounds.left-expand).coerceAtLeast(0), (bounds.top-expand).coerceAtLeast(0),
                    (bounds.right+expand).coerceAtMost(screenshot.width), (bounds.bottom+expand).coerceAtMost(screenshot.height))
                var n = 0
                for (y in region.top until region.bottom step 2) for (x in region.left until region.right step 2)
                    if (near(screenshot.getPixel(x,y),rgb)) n++
                n >= minimum
            } finally { screenshot.recycle() }
        }
    }
    private fun result(light: Boolean, expectedCount: Int, owner: VideoAuditViewModel, generation: Long) {
        val state = vm().uiState.value
        check(vm() === owner && state.generation == generation && state.auditStatus == VideoAuditStatus.COMPLETE)
        check(state.currentPreviewBitmap != null && state.currentFrame == state.totalFrames && state.totalFrames > 0)
        check(state.frontFacings == expectedCount && state.targetResolution == 640 &&
            state.confThresh == 0.30f && state.nmsThresh == 0.45f && state.depthMultiplier == 1 &&
            state.canCommitReview && !state.isSaved && state.lastSavedSessionId == null &&
            owner.savingDrafts.value.isEmpty() && app.nativeEngine.activeVideoTrackerEpoch.value == null)
        val countLabel = visible(text(R.string.txt_unique_products))
        val observed = requireNotNull(countLabel.parent?.findObject(By.text(Pattern.compile("[0-9]+")))?.text?.toIntOrNull())
        check(observed == expectedCount)
        checkBars(light)
        swatch(R.string.txt_unique_products, if (light) 0xD1FAE5 else 0x064E3B)
        swatch(R.string.res_640_hd, if (light) 0xD1FAE5 else 0x064E3B)
        swatch(R.string.btn_save_session, if (light) 0x065F46 else 0x10B981)
        swatch(R.string.btn_import_video, if (light) 0xF8FAFC else 0x0F172A, expand = 12)
        noInventoryOrNetwork()
    }

    /** Fixed compact viewport sample, safely inside the top image region at 400x800. */
    private fun previewPixels(): IntArray {
        device.waitForIdle(1_000)
        val shot = requireNotNull(inst.uiAutomation.takeScreenshot())
        try {
            check(shot.width == 400 && shot.height == 800)
            return (60 until 140 step 4).flatMap { y ->
                (40 until 360 step 4).map { x -> shot.getPixel(x,y) }
            }.toIntArray()
        } finally { shot.recycle() }
    }

    @Test fun actualBilingualVideoReviewAppearance() {
        check(InstrumentationRegistry.getArguments().getString("videoAppearanceFixture") == "true")
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64" && storage.read() == ShelfPulseThemeMode.DARK)
        noInventoryOrNetwork()
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("en") }
        val clip = File(app.cacheDir,"synthetic-short.mp4")
        check(clip.isFile && clip.length() in 1L..100_000L)
        val mp4 = clip.readBytes()
        val resolver = app.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME,imageName)
                put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH,Environment.DIRECTORY_MOVIES + "/ShelfPulse synthetic QA")
                put(MediaStore.Video.Media.IS_PENDING,1)
            }))
        fun owned() {
            check(uri.authority == MediaStore.AUTHORITY && uri.pathSegments.firstOrNull() == MediaStore.VOLUME_EXTERNAL_PRIMARY)
            requireNotNull(resolver.query(uri,arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)).use { row ->
                check(row.moveToFirst() && row.getString(0) == app.packageName &&
                    row.getString(1) == imageName && !row.moveToNext())
            }
        }
        var primary: Throwable? = null
        try {
            owned()
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(mp4) }
            check(resolver.update(uri,ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING,0) },null,null) == 1)
            owned()
            check(requireNotNull(resolver.openInputStream(uri)).use { it.readBytes().contentEquals(mp4) })
            val host = inst.startActivitySync(Intent(app,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            await("Model ready on actual resumed app",60_000) {
                resumed() === host && app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() != null
            }
            click(R.string.tab_video_audit)
            checkBars(false)
            swatch(R.string.video_audit_title,0x1E293B,expand=12)
            swatch(R.string.btn_import_video,0x10B981)
            marker("actual_english_dark_video_empty")
            click(R.string.tab_history)
            click(R.string.appearance_title)
            click(R.string.appearance_light)
            await("Light persisted before import") { storage.read() == ShelfPulseThemeMode.LIGHT }
            click(R.string.btn_close)
            click(R.string.tab_video_audit)
            checkBars(true)
            swatch(R.string.video_audit_title,0xFFFFFF,expand=12)
            swatch(R.string.btn_import_video,0x065F46)
            marker("actual_english_light_video_empty")
            val owner = vm()
            check(owner.uiState.value.videoUri == null && owner.uiState.value.auditStatus == VideoAuditStatus.IDLE)
            click(R.string.btn_import_video)
            val thumb = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumb),30_000))
            val images = device.findObjects(thumb)
            check(images.size == 1)
            images.single().click()
            await("Actual video picker metadata",30_000) {
                check(owner.uiState.value.auditStatus != VideoAuditStatus.FAILED)
                resumed() === host && owner.uiState.value.canStart
            }
            check(requireNotNull(resolver.openInputStream(checkNotNull(owner.uiState.value.videoUri))).use { it.readBytes().contentEquals(mp4) })
            swatch(R.string.btn_start_audit,0x065F46)
            click(R.string.btn_start_audit)
            await("Actual NCNN complete video audit",90_000) {
                check(owner.uiState.value.auditStatus != VideoAuditStatus.FAILED && owner.uiState.value.auditStatus != VideoAuditStatus.PARTIAL)
                owner.uiState.value.canSave
            }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { owner.awaitRetiredAudit() } }
            val state = owner.uiState.value
            val generation = state.generation
            val count = state.frontFacings
            result(true,count,owner,generation)
            marker("actual_english_light_picker_complete_video")
            val lightViewport = previewPixels()
            click(R.string.btn_save_session)
            swatch(R.string.dialog_session_title,0x1E293B,expand=16,minimum=30)
            click(R.string.btn_cancel)
            await("Save dialog not dismissed") { !device.hasObject(By.text(text(R.string.dialog_session_title))) }
            noInventoryOrNetwork()
            marker("actual_light_save_dialog_retained_dark_no_save")
            selectAppearance(ShelfPulseThemeMode.DARK)
            result(false,count,owner,generation)
            check(previewPixels().contentEquals(lightViewport)) { "Actual fixed video viewport colors changed with appearance" }
            marker("actual_english_dark_same_complete_video_fixed_viewport")
            inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("ar") }
            await("Arabic Activity not resumed") { resumed()?.resources?.configuration?.locales?.get(0)?.language == "ar" }
            visible(text(R.string.txt_unique_products))
            result(false,count,owner,generation)
            marker("actual_arabic_dark_same_complete_video")
            selectAppearance(ShelfPulseThemeMode.LIGHT)
            result(true,count,owner,generation)
            marker("actual_arabic_light_same_complete_video")
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            mp4.fill(0)
            try {
                owned()
                check(resolver.delete(uri,null,null) == 1)
                check(clip.delete())
                resumed()?.let { host -> inst.runOnMainSync { host.finish() } }
                noInventoryOrNetwork()
            } catch (failure: Throwable) {
                val original = primary
                if (original == null) throw failure else original.addSuppressed(failure)
            }
        }
        marker("actual_owned_synthetic_media_cleanup_no_inventory_or_sync")
    }
}
