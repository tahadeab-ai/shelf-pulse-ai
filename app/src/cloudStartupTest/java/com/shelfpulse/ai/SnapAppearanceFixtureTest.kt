package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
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
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern
import kotlin.math.abs

/** Actual system picker and NCNN, one generated app-owned image; no inventory/ERP action. */
@RunWith(AndroidJUnit4::class)
class SnapAppearanceFixtureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as ShelfPulseApplication
    private val device = UiDevice.getInstance(inst)
    private val storage = ShelfPulseThemeStorage(app)
    private val imageName = "shelfpulse-synthetic-appearance-only.png"
    private val imageRgb = 0x426580
    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("snap_appearance_fixture", value) })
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
    private fun vm(): SnapVerifyViewModel {
        var vm: SnapVerifyViewModel? = null
        inst.runOnMainSync {
            val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single()
            vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java]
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
        await("Expected enabled actual control: $value") { device.findObject(By.text(value))?.isEnabled == true }
        checkNotNull(device.findObject(By.text(value))).click()
    }
    private fun selectAppearance(mode: ShelfPulseThemeMode) {
        click(R.string.tab_history)
        click(R.string.appearance_title)
        check(device.wait(Until.hasObject(By.textContains(text(R.string.appearance_partial_scope))), 10_000))
        click(if (mode == ShelfPulseThemeMode.DARK) R.string.appearance_dark else R.string.appearance_light)
        await("Appearance not persisted") { storage.read() == mode }
        click(R.string.btn_close)
        await("Appearance dialog not closed") { !device.hasObject(By.text(text(R.string.appearance_system))) }
        click(R.string.tab_snap_verify)
        await("Actual frozen review not shown after navigation") { device.hasObject(By.text(text(R.string.txt_products_detected))) }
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
    private fun labelBounds(id: Int): Rect {
        val value = text(id)
        return requireNotNull(device.wait(Until.findObject(By.text(value)), 15_000)) {
            "Actual localized result label missing: $value"
        }.visibleBounds
    }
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
    private fun fixedViewport() {
        // The generated wide image produces letterbox space in the dedicated
        // review viewport. Count both original synthetic pixels and fixed dark
        // image-space background between the actual controls, not nav/shell.
        await("Expected unchanged image and fixed dark letterbox") {
            val top = labelBounds(R.string.btn_link_barcode_sku).bottom + 8
            val bottom = labelBounds(R.string.btn_retake).top - 8
            val shot = inst.uiAutomation.takeScreenshot() ?: return@await false
            try {
                var image = 0
                var dark = 0
                for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(shot.height) step 4)
                    for (x in shot.width / 4 until shot.width * 3 / 4 step 4) {
                        val p = shot.getPixel(x,y)
                        if (near(p,imageRgb)) image++
                        if (near(p,0x0F172A)) dark++
                    }
                image >= 30 && dark >= 30
            } finally { shot.recycle() }
        }
    }
    private fun result(light: Boolean, expectedCount: Int, owner: SnapVerifyViewModel, generation: Long) {
        val state = vm().uiState.value
        check(vm() === owner && state.generation == generation && state.scanStatus == PhotoScanStatus.READY)
        val bitmap = checkNotNull(state.capturedBitmap)
        check(bitmap.width == 640 && bitmap.height == 180)
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row,0,bitmap.width,0,y,bitmap.width,1)
            check(row.all { it == (0xFF000000.toInt() or imageRgb) }) { "Actual imported pixels differ from synthetic input" }
        }
        check(state.visibleCount == expectedCount && state.scanMode == ScanMode.SINGLE_640 &&
            state.liveConfFilter == 0.32f && state.nmsThresh == 0.45f && state.depthMultiplier == 1 &&
            state.canCommitReview && !state.isSaved && state.lastSavedSessionId == null &&
            owner.savingDrafts.value.isEmpty() && state.detections.none { it.isManualMarker || it.isExcluded })
        val countLabel = requireNotNull(device.wait(Until.findObject(By.text(text(R.string.txt_products_detected))), 20_000))
        val observed = requireNotNull(countLabel.parent?.findObject(By.text(Pattern.compile("[0-9]+")))?.text?.toIntOrNull())
        check(observed == expectedCount)
        checkBars(light)
        swatch(R.string.txt_products_detected, if (light) 0xD1FAE5 else 0x064E3B)
        swatch(R.string.mode_single_640, if (light) 0x065F46 else 0x10B981)
        swatch(R.string.btn_save_session, if (light) 0x065F46 else 0x10B981)
        swatch(R.string.btn_retake, if (light) 0xF8FAFC else 0x0F172A, expand = 12)
        fixedViewport()
        // Real model decides the hint. Do not synthesize detections to force it.
        if (state.showLowConfidenceReviewHint) swatch(R.string.photo_low_confidence_review, if (light) 0xFEF3C7 else 0x78350F)
        noInventoryOrNetwork()
    }

    @Test fun actualBilingualSnapReviewAppearance() {
        check(InstrumentationRegistry.getArguments().getString("snapAppearanceFixture") == "true")
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64" && storage.read() == ShelfPulseThemeMode.DARK)
        noInventoryOrNetwork()
        val locale = requireNotNull(app.getSystemService(LocaleManager::class.java))
        inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("en") }
        val bitmap = Bitmap.createBitmap(640,180,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF000000.toInt() or imageRgb)
        val png = ByteArrayOutputStream().use { out ->
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,out)); out.toByteArray() }
            finally { bitmap.recycle() }
        }
        val resolver = app.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,imageName)
                put(MediaStore.Images.Media.MIME_TYPE,"image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_PICTURES + "/ShelfPulse synthetic QA")
                put(MediaStore.Images.Media.IS_PENDING,1)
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
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(png) }
            check(resolver.update(uri,ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING,0) },null,null) == 1)
            owned()
            check(requireNotNull(resolver.openInputStream(uri)).use { it.readBytes().contentEquals(png) })
            val host = inst.startActivitySync(Intent(app,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            await("Model ready on actual resumed app",60_000) {
                resumed() === host && app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() != null
            }
            val owner = vm()
            check(owner.uiState.value.capturedBitmap == null && owner.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            val button = requireNotNull(device.wait(Until.findObject(By.desc(text(R.string.btn_import_photo)).pkg(app.packageName)),30_000))
            check(button.isEnabled && !button.visibleBounds.isEmpty)
            button.click()
            val thumb = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumb),30_000))
            val images = device.findObjects(thumb)
            check(images.size == 1)
            images.single().click()
            await("Actual picker returns real NCNN result",90_000) {
                check(owner.uiState.value.scanStatus != PhotoScanStatus.FAILED)
                resumed() === host && owner.uiState.value.scanStatus == PhotoScanStatus.READY
            }
            val state = owner.uiState.value
            val generation = state.generation
            val count = state.visibleCount
            check(count == state.detections.count { it.score >= state.liveConfFilter })
            result(false,count,owner,generation)
            marker("actual_english_dark_picker_result_fixed_image")
            selectAppearance(ShelfPulseThemeMode.LIGHT)
            result(true,count,owner,generation)
            marker("actual_english_light_same_result_fixed_image")
            click(R.string.btn_save_session)
            swatch(R.string.dialog_session_title,0x1E293B,expand=16,minimum=30)
            click(R.string.btn_cancel)
            await("Save dialog not dismissed") { !device.hasObject(By.text(text(R.string.dialog_session_title))) }
            noInventoryOrNetwork()
            marker("actual_light_save_dialog_retained_dark_no_save")
            inst.runOnMainSync { locale.applicationLocales = LocaleList.forLanguageTags("ar") }
            await("Arabic Activity not resumed") { resumed()?.resources?.configuration?.locales?.get(0)?.language == "ar" }
            await("Arabic actual result not shown") { device.hasObject(By.text(text(R.string.txt_products_detected))) }
            result(true,count,owner,generation)
            marker("actual_arabic_light_same_result_fixed_image")
            selectAppearance(ShelfPulseThemeMode.DARK)
            result(false,count,owner,generation)
            marker("actual_arabic_dark_same_result_fixed_image")
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            png.fill(0)
            try {
                owned()
                check(resolver.delete(uri,null,null) == 1)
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
