package com.shelfpulse.ai

import android.app.LocaleManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import java.security.MessageDigest
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPulseModelStartupTest {
    @Test
    fun nativeLoadFailureBlocksAuditUntilRealRetrySucceeds() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT >= 33)
        val language = InstrumentationRegistry.getArguments().getString("startupLocale")
        check(language == "en" || language == "ar")
        val locales = LocaleList.forLanguageTags(language!!)
        checkNotNull(app.getSystemService(LocaleManager::class.java)).applicationLocales = locales
        val localized = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocales(locales) }
        )
        val device = UiDevice.getInstance(instrumentation)
        fun text(resource: Int) = By.text(localized.getString(resource)).pkg(app.packageName)
        fun desc(resource: Int) = By.desc(localized.getString(resource)).pkg(app.packageName)
        fun clickTab(resource: Int) {
            checkNotNull(device.wait(Until.findObject(text(resource)), 10_000)).click()
            val deadline = android.os.SystemClock.uptimeMillis() + 5_000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                var node = device.findObject(text(resource))
                while (node != null) {
                    if (node.isSelected) return
                    node = node.parent
                }
                android.os.SystemClock.sleep(100)
            }
            error("Navigation tab did not become selected: " + localized.getString(resource))
        }
        fun assertScanBlockedAndHistoryWorks() {
            for (tab in listOf(R.string.tab_snap_verify, R.string.tab_live_scan, R.string.tab_video_audit)) {
                clickTab(tab)
                check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
                check(!device.hasObject(desc(R.string.btn_capture)))
                check(!device.hasObject(desc(R.string.btn_import_photo)))
                check(!device.hasObject(text(R.string.btn_import_video)))
            }
            clickTab(R.string.tab_history)
            check(device.wait(Until.hasObject(text(R.string.history_title)), 15_000))
            check(!device.hasObject(text(R.string.model_init_failed_title)))
            clickTab(R.string.tab_snap_verify)
            check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
        }
        fun launchFreshActivity(): MainActivity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ) as MainActivity
        fun await(label: String, timeoutMs: Long = 20_000, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error("Timed out: $label")
        }
        fun retryAndCheck(hasPhotoDraft: Boolean = false) {
            checkNotNull(device.wait(Until.findObject(text(R.string.model_retry).enabled(true)), 10_000)).click()
            if (hasPhotoDraft) {
                check(device.wait(Until.hasObject(text(R.string.btn_save_session).enabled(true)), 45_000))
            } else {
                check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
            }
            check(!device.hasObject(text(R.string.model_init_failed_title)))
        }
        fun digest(input: InputStream): String = input.use {
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var n = it.read(buffer)
            while (n >= 0) {
                if (n > 0) md.update(buffer, 0, n)
                n = it.read(buffer)
            }
            md.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }

        // Only the disposable emulator package's private test files are modified.
        // A nonempty invalid parameter magic must fail NCNN loading after asset
        // path preparation, rather than exercising the missing-file branch.
        val models = File(app.filesDir, "models").apply { mkdirs() }
        val param = File(models, "model.ncnn.param")
        val bin = File(models, "model.ncnn.bin")
        param.writeText("0\n")
        bin.writeBytes(byteArrayOf(0))
        @Suppress("DEPRECATION")
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionCode
        check(app.getSharedPreferences("model_asset_prefs", 0).edit()
            .putInt("extracted_version_code", version).commit())

        val activity = launchFreshActivity()
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 30_000)) {
            "Native load failure was not shown in the selected language"
        }
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language native_failure_history_accessible_scan_blocked")

        // Leave both nonempty corrupt fixture files in place. Retry must restore
        // the bundled files itself, not depend on the test deleting them.
        check(param.readText() == "0\n")
        check(bin.readBytes().contentEquals(byteArrayOf(0)))
        retryAndCheck()
        fun verifyPackagedFiles() {
            for ((file, assetName) in listOf(param to "model.ncnn.param", bin to "model.ncnn.bin")) {
                check(digest(file.inputStream()) == digest(app.assets.open("models/$assetName")))
            }
        }
        verifyPackagedFiles()
        val engine = (app.applicationContext as ShelfPulseApplication).nativeEngine
        check(engine.modelReady.value)
        Log.i("ShelfPulseStartupQA", "startup=$language retry_restored_model_audit_visible")

        // Create a real, unsaved photo review with a manual marker, and a completed
        // real video audit using only synthetic local test content.
        lateinit var snap: SnapVerifyViewModel
        lateinit var live: LiveScanViewModel
        lateinit var video: VideoAuditViewModel
        instrumentation.runOnMainSync {
            val owners = ViewModelProvider(activity)
            snap = owners[SnapVerifyViewModel::class.java]
            live = owners[LiveScanViewModel::class.java]
            video = owners[VideoAuditViewModel::class.java]
            val synthetic = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
            synthetic.eraseColor(Color.rgb(75, 95, 115))
            snap.processImportedBitmap(synthetic)
        }
        await("completed photo inference", 30_000) { snap.uiState.value.canSaveResult }
        instrumentation.runOnMainSync { snap.addManualMarker(0.5f, 0.5f) }
        val photo = snap.uiState.value
        check(photo.detections.any { it.isManualMarker } && !photo.isSaved)

        val shortVideo = File(app.cacheDir, "synthetic-short.mp4")
        val longVideo = File(app.cacheDir, "synthetic-long.mp4")
        check(shortVideo.length() > 0 && longVideo.length() > 0)
        instrumentation.runOnMainSync { video.setVideoUri(app, Uri.fromFile(shortVideo)) }
        await("video metadata") { video.uiState.value.canStart }
        instrumentation.runOnMainSync { video.startAudit(app) }
        await("completed short synthetic video", 45_000) { video.uiState.value.canSave }
        val completedVideo = video.uiState.value

        // Actual CameraX opens the disposable back camera while Live Scan is
        // visible. On an engine failure the active Activity remains, but the
        // screen's owned camera use cases must be released.
        val manager = app.getSystemService(CameraManager::class.java)
        val backId = manager.cameraIdList.first {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        val available = AtomicReference<Boolean?>(null)
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) { if (cameraId == backId) available.set(true) }
            override fun onCameraUnavailable(cameraId: String) { if (cameraId == backId) available.set(false) }
        }
        manager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
        val retiredEpoch = engine.modelEpoch() ?: error("Missing initial epoch")
        try {
            await("back camera idle before Live") { available.get() == true }
            clickTab(R.string.tab_live_scan)
            await("real camera bound in Live Scan") { available.get() == false }
            param.writeText("0\n")
            check(!engine.setBackend(false))
            check(!engine.modelReady.value)
            check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
            await("back camera released on diagnostic") { available.get() == true }
            Log.i("ShelfPulseStartupQA", "startup=$language camera_released_while_activity_alive")
        } finally {
            manager.unregisterAvailabilityCallback(callback)
        }
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language backend_failure_history_accessible_scan_blocked")
        retryAndCheck(hasPhotoDraft = true)
        verifyPackagedFiles()
        check(engine.modelReady.value && engine.modelEpoch() != retiredEpoch)
        instrumentation.runOnMainSync {
            val owners = ViewModelProvider(activity)
            check(owners[SnapVerifyViewModel::class.java] === snap)
            check(owners[LiveScanViewModel::class.java] === live)
            check(owners[VideoAuditViewModel::class.java] === video)
        }
        check(snap.uiState.value == photo && snap.uiState.value.canSaveResult)
        check(video.uiState.value == completedVideo && video.uiState.value.canSave)
        var staleRan = false
        check(engine.runForModelEpoch(retiredEpoch) { staleRan = true; engine.resetTracker() } == null)
        check(!staleRan && !live.uiState.value.canSaveLiveResult)
        Log.i("ShelfPulseStartupQA", "startup=$language recovered_drafts_and_retired_epoch_rejected")

        // A real active Video Audit must become non-saveable when a new reload
        // fails. Retry is never allowed to re-enter using its previous epoch.
        instrumentation.runOnMainSync { video.setVideoUri(app, Uri.fromFile(longVideo)) }
        await("long video metadata") { video.uiState.value.canStart }
        instrumentation.runOnMainSync {
            video.startAudit(app)
            check(video.uiState.value.isAuditing)
        }
        param.writeText("0\n")
        check(!engine.setBackend(false))
        check(!engine.modelReady.value)
        await("old video cancelled or failed") { !video.uiState.value.isAuditing && !video.uiState.value.canSave }
        assertScanBlockedAndHistoryWorks()
        check(!video.uiState.value.canSave)
        Log.i("ShelfPulseStartupQA", "startup=$language active_video_retired_no_save")

        // Same-process Activity recreation must reattempt loading rather than
        // interpreting cached readiness as current. The corrupt file remains.
        launchFreshActivity()
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 30_000))
        check(!engine.modelReady.value)
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language recreated_after_backend_failure")
        check(param.readText() == "0\n")
        retryAndCheck()
        verifyPackagedFiles()
        check(engine.modelReady.value)
        Log.i("ShelfPulseStartupQA", "startup=$language backend_retry_restored_model")
    }
}
