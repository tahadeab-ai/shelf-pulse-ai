package com.shelfpulse.ai

import android.app.LocaleManager
import android.app.Activity
import android.app.Application
import android.os.Bundle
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
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.nio.ByteBuffer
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
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.InventoryDao
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.shelfpulse.ai.ui.NavigationTab
import com.shelfpulse.ai.ui.reconcileLiveScreenAdmission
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
        check(!com.shelfpulse.ai.data.sync.SyncPreferences(app).readState().config.enabled)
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
            check(device.wait(Until.hasObject(text(R.string.inventory_local_retention)), 15_000))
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

        // Real bilingual settings UI on the disposable emulator only. Use an
        // invented HTTPS recipient, disable autosync, and make no network call.
        val syncPrefs = com.shelfpulse.ai.data.sync.SyncPreferences(app)
        val denial = app.getSharedPreferences(com.shelfpulse.ai.data.sync.SyncPreferences.BLOCK_NAME, 0)
        val encrypted = File(app.applicationInfo.dataDir,
            "shared_prefs/${com.shelfpulse.ai.data.sync.SyncPreferences.SECURE_NAME}.xml")
        try {
            val fixtureConfig = com.shelfpulse.ai.data.sync.SyncConfig(
                enabled = true, endpointUrl = "https://fixture.example.invalid/sync",
                bearerToken = "synthetic-ui-only-$language", autoSyncOnSave = false)
            check(syncPrefs.saveSyncConfig(fixtureConfig).isSuccess)
            clickTab(R.string.tab_history)
            checkNotNull(device.wait(Until.findObject(desc(R.string.sheet_integrations_title)), 10_000)).click()
            check(device.wait(Until.hasObject(text(R.string.lbl_enable_sync)), 10_000))
            // Simulate another settings owner retiring the stored connection
            // while this actual sheet remains open. No network call.
            check(com.shelfpulse.ai.data.sync.SyncPreferences(app).clearSyncCredentials().isSuccess)
            check(device.wait(Until.hasObject(text(R.string.sync_settings_changed)), 10_000))
            check(syncPrefs.readState().config.bearerToken.isEmpty())
            checkNotNull(device.wait(Until.findObject(text(R.string.btn_close).enabled(true)), 10_000)).click()
            check(device.wait(Until.gone(text(R.string.sync_settings_changed)), 10_000))
            check(syncPrefs.saveSyncConfig(fixtureConfig).isSuccess)
            val binding = requireNotNull(syncPrefs.readState().binding())
            val original = encrypted.readBytes()
            check(denial.edit().putBoolean(com.shelfpulse.ai.data.sync.SyncPreferences.KEY_BLOCKED, true).commit())
            check(syncPrefs.readState().issue == com.shelfpulse.ai.data.sync.SyncStorageIssue.UNAVAILABLE)
            clickTab(R.string.tab_history)
            checkNotNull(device.wait(Until.findObject(desc(R.string.sheet_integrations_title)), 10_000)).click()
            check(device.wait(Until.hasObject(text(R.string.sync_storage_error)), 10_000))

            // The modal sheet is scrollable and may initially be partially
            // expanded. A visible error near its top does not imply that the
            // Save/Disconnect controls at the bottom are exposed to UIAutomator.
            // Resolve the actual button semantics rather than a Text child.
            fun buttonForLabel(label: androidx.test.uiautomator.UiObject2): androidx.test.uiautomator.UiObject2? {
                var node: androidx.test.uiautomator.UiObject2? = label
                while (node != null) {
                    if (node.className == "android.widget.Button" || node.isClickable) return node
                    node = node.parent
                }
                return null
            }
            fun findSheetButton(resource: Int): androidx.test.uiautomator.UiObject2 {
                repeat(6) { attempt ->
                    val label = device.wait(Until.findObject(text(resource)), 1_500)
                    val button = label?.let(::buttonForLabel)
                    if (button != null && !button.visibleBounds.isEmpty) return button
                    if (attempt < 5) {
                        val x = device.displayWidth / 2
                        check(device.swipe(x, device.displayHeight * 78 / 100,
                            x, device.displayHeight * 32 / 100, 25))
                        SystemClock.sleep(350)
                    }
                }
                error("Settings button not visible: " + localized.getString(resource))
            }
            val save = findSheetButton(R.string.btn_save_config)
            check(!save.isEnabled) { "Ordinary Save remained enabled with unavailable credentials" }
            Log.i("ShelfPulseStartupQA", "startup=$language unavailable_save_button_disabled")

            fun openDisconnectDialog() {
                val disconnect = findSheetButton(R.string.sync_disconnect)
                check(disconnect.isEnabled && disconnect.isClickable)
                disconnect.click()
                check(device.wait(Until.hasObject(text(R.string.sync_disconnect_confirm)), 10_000))
            }
            openDisconnectDialog()
            checkNotNull(device.wait(Until.findObject(By.text(localized.getString(android.R.string.cancel)).enabled(true)), 10_000)).click()
            check(device.wait(Until.gone(text(R.string.sync_disconnect_confirm)), 10_000))
            check(encrypted.readBytes().contentEquals(original))
            check(denial.getBoolean(com.shelfpulse.ai.data.sync.SyncPreferences.KEY_BLOCKED, false))
            openDisconnectDialog()
            // Anchor to the confirmation dialog's message, not the matching
            // underlying sheet label or the dialog's non-clickable title.
            val message = checkNotNull(device.findObject(text(R.string.sync_disconnect_confirm)))
            var dialog: androidx.test.uiautomator.UiObject2? = message.parent
            var confirm: androidx.test.uiautomator.UiObject2? = null
            while (dialog != null && confirm == null) {
                confirm = dialog.findObjects(text(R.string.sync_disconnect))
                    .mapNotNull(::buttonForLabel)
                    .firstOrNull { it.isEnabled && it.isClickable }
                dialog = dialog.parent
            }
            checkNotNull(confirm) { "No actionable confirmation button in Disconnect dialog" }.click()
            await("confirmed disconnect clears credentials") {
                val state = syncPrefs.readState()
                state.issue == null && state.binding() == null && state.config.bearerToken.isEmpty()
            }
            check(!denial.getBoolean(com.shelfpulse.ai.data.sync.SyncPreferences.KEY_BLOCKED, false))
            check(!encrypted.exists() || !encrypted.readBytes().contentEquals(original))
            check(device.wait(Until.gone(text(R.string.sync_storage_error)), 10_000))
            check(binding.connectionId.isNotBlank())
            Log.i("ShelfPulseStartupQA", "startup=$language unavailable_save_disabled_disconnect_confirmed")
        } finally {
            check(syncPrefs.clearSyncCredentials().isSuccess)
        }
        clickTab(R.string.tab_snap_verify)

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
            check(snap.processImportedBitmap(synthetic, snap.captureModelEpoch()))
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
        var retiredEpoch = engine.modelEpoch() ?: error("Missing initial epoch")
        val retiredDetector = checkNotNull(snap.captureModelEpoch())
        try {
            await("back camera idle before Live") { available.get() == true }
            clickTab(R.string.tab_live_scan)
            await("real camera bound in Live Scan") { available.get() == false && live.captureModelEpoch() != null }
            retiredEpoch = checkNotNull(live.captureModelEpoch())
            param.writeText("0\n")
            check(!engine.setBackend(false))
            check(!engine.modelReady.value)
            check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
            await("back camera released on diagnostic") { available.get() == true }
            Log.i("ShelfPulseStartupQA", "startup=$language camera_released_while_activity_alive")
        } finally {
            manager.unregisterAvailabilityCallback(callback)
        }
        // Completed draft review is available even though the failed engine
        // cannot capture/re-analyze. Exercise the actual UI save buttons against
        // the disposable emulator database; no sync configuration or real data.
        val repository = (app.applicationContext as ShelfPulseApplication).repository
        val dao = (app.applicationContext as ShelfPulseApplication).database.inventoryDao()
        fun sessions() = runBlocking { withTimeout(5_000) { repository.allSessions.first() } }
        val before = sessions().map { it.id }.toSet()
        clickTab(R.string.tab_snap_verify)
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
        check(device.wait(Until.hasObject(text(R.string.btn_save_session).enabled(true)), 15_000))
        check(!device.hasObject(desc(R.string.btn_capture)))
        check(snap.uiState.value == photo)
        // Compose may expose an enabled Text descendant inside a disabled
        // button; exercise the actual tap and assert no new scan/navigation.
        for (resource in listOf(R.string.btn_retake, R.string.btn_import_photo)) {
            checkNotNull(device.wait(Until.findObject(text(resource)), 5_000)).click()
            device.waitForIdle()
            SystemClock.sleep(300)
            check(device.currentPackageName == app.packageName && snap.uiState.value == photo)
            check(device.hasObject(text(R.string.btn_save_session).enabled(true)))
        }
        checkNotNull(device.findObject(text(R.string.btn_save_session).enabled(true))).click()
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_save).enabled(true)), 10_000)).click()
        await("photo save while engine failed") {
            snap.uiState.value.scanStatus == PhotoScanStatus.IDLE &&
                sessions().any { it.id !in before && it.mode.startsWith("SNAP_VERIFY") }
        }
        check(!engine.modelReady.value)
        clickTab(R.string.tab_video_audit)
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
        check(device.wait(Until.hasObject(text(R.string.btn_save_session).enabled(true)), 15_000))
        check(video.uiState.value == completedVideo)
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_import_video)), 5_000)).click()
        device.waitForIdle()
        SystemClock.sleep(300)
        check(device.currentPackageName == app.packageName && video.uiState.value == completedVideo)
        check(device.hasObject(text(R.string.btn_save_session).enabled(true)))
        checkNotNull(device.findObject(text(R.string.btn_save_session).enabled(true))).click()
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_save).enabled(true)), 10_000)).click()
        await("video save while engine failed") {
            video.uiState.value.auditStatus == VideoAuditStatus.IDLE &&
                sessions().any { it.id !in before && it.mode == "VIDEO_AUDIT" }
        }
        val committed = sessions().filter { it.id !in before }
        check(committed.size == 2 && committed.all { it.syncStatus == "LOCAL_ONLY" })
        check(committed.single { it.mode.startsWith("SNAP_VERIFY") }.totalCount == photo.totalCountWithDepth)
        check(committed.single { it.mode == "VIDEO_AUDIT" }.totalCount == completedVideo.totalCountWithDepth)
        check(!engine.modelReady.value)
        Log.i("ShelfPulseStartupQA", "startup=$language completed_drafts_saved_while_engine_failed")
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language backend_failure_history_accessible_scan_blocked")
        retryAndCheck()
        verifyPackagedFiles()
        check(engine.modelReady.value && engine.modelEpoch() != retiredEpoch)
        instrumentation.runOnMainSync {
            val owners = ViewModelProvider(activity)
            check(owners[SnapVerifyViewModel::class.java] === snap)
            check(owners[LiveScanViewModel::class.java] === live)
            check(owners[VideoAuditViewModel::class.java] === video)
            val stale = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            val state = snap.uiState.value
            check(!snap.processCapturedBitmap(stale, retiredDetector))
            check(snap.uiState.value == state)
            stale.recycle()
        }
        var staleRan = false
        check(engine.runForModelEpoch(retiredEpoch) { staleRan = true; engine.resetTracker() } == null)
        check(!staleRan && !live.uiState.value.canSaveLiveResult)
        Log.i("ShelfPulseStartupQA", "startup=$language stale_capture_and_tracker_epoch_rejected")

        // Deterministically pause only the DAO save boundary, then delegate
        // to the actual emulator Room DAO after a newer real draft exists.
        class PausingDao(private val real: InventoryDao) : InventoryDao by real {
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            override suspend fun saveFullSession(session: InventorySessionEntity, records: List<ShelfScanRecordEntity>): Long {
                entered.complete(Unit)
                resume.await()
                return real.saveFullSession(session, records)
            }
        }
        fun awaitGate(gate: PausingDao) = runBlocking { withTimeout(10_000) { gate.entered.await() } }
        val photoGate = PausingDao(dao)
        lateinit var delayedSnap: SnapVerifyViewModel
        val photoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            delayedSnap = SnapVerifyViewModel(engine, InventoryRepository(photoGate))
            val a = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(delayedSnap.processImportedBitmap(a, delayedSnap.captureModelEpoch()))
        }
        await("photo A ready") { delayedSnap.uiState.value.canSaveResult }
        try {
            instrumentation.runOnMainSync {
                delayedSnap.addManualMarker(0.5f, 0.5f)
                check(delayedSnap.saveSession("QA delayed photo A $language", "") { photoDone.complete(it) })
            }
            awaitGate(photoGate)
            instrumentation.runOnMainSync {
                check(delayedSnap.uiState.value.generation in delayedSnap.savingDrafts.value)
                delayedSnap.setDepthMultiplier(2)
                check(!delayedSnap.saveSession("QA rejected duplicate photo", "") { error("duplicate persisted") })
                delayedSnap.reset()
                val b = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                check(delayedSnap.processImportedBitmap(b, delayedSnap.captureModelEpoch()))
            }
            await("photo B ready") { delayedSnap.uiState.value.canSaveResult }
            val b = delayedSnap.uiState.value
            photoGate.resume.complete(Unit)
            val aId = runBlocking { withTimeout(10_000) { photoDone.await() } }
            check(sessions().any { it.id == aId && it.shelfLocation == "QA delayed photo A $language" })
            check(delayedSnap.uiState.value == b)
        } finally {
            photoGate.resume.complete(Unit)
            instrumentation.runOnMainSync { delayedSnap.reset() }
        }
        Log.i("ShelfPulseStartupQA", "startup=$language delayed_photo_save_preserved_new_draft")
        val videoGate = PausingDao(dao)
        lateinit var delayedVideo: VideoAuditViewModel
        val videoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            delayedVideo = VideoAuditViewModel(engine, InventoryRepository(videoGate))
            delayedVideo.setVideoUri(app, Uri.fromFile(shortVideo))
        }
        await("video A metadata") { delayedVideo.uiState.value.canStart }
        instrumentation.runOnMainSync { delayedVideo.startAudit(app) }
        await("video A ready", 45_000) { delayedVideo.uiState.value.canSave }
        try {
            instrumentation.runOnMainSync {
                check(delayedVideo.saveSession("QA delayed video A $language", "") { videoDone.complete(it) })
            }
            awaitGate(videoGate)
            instrumentation.runOnMainSync {
                check(delayedVideo.uiState.value.generation in delayedVideo.savingDrafts.value)
                delayedVideo.setDepthMultiplier(2)
                check(!delayedVideo.saveSession("QA rejected duplicate video", "") { error("duplicate persisted") })
                delayedVideo.setVideoUri(app, Uri.fromFile(longVideo))
            }
            await("video B metadata") { delayedVideo.uiState.value.canStart }
            instrumentation.runOnMainSync {
                delayedVideo.startAudit(app)
                check(delayedVideo.uiState.value.isAuditing)
            }
            val bGeneration = delayedVideo.uiState.value.generation
            videoGate.resume.complete(Unit)
            val aId = runBlocking { withTimeout(10_000) { videoDone.await() } }
            check(sessions().any { it.id == aId && it.shelfLocation == "QA delayed video A $language" })
            check(delayedVideo.uiState.value.generation == bGeneration)
            check(delayedVideo.uiState.value.videoUri == Uri.fromFile(longVideo))
            check(delayedVideo.uiState.value.auditStatus in listOf(VideoAuditStatus.RUNNING, VideoAuditStatus.COMPLETE))
        } finally {
            videoGate.resume.complete(Unit)
            instrumentation.runOnMainSync { delayedVideo.cancelAudit() }
            runBlocking { withTimeout(10_000) { delayedVideo.awaitRetiredAudit() } }
        }
        Log.i("ShelfPulseStartupQA", "startup=$language delayed_video_save_preserved_new_audit")

        // A picker opened while the exact draft is saving must survive its
        // successful cleanup once, preserving the detector token.
        val pendingPhotoGate = PausingDao(dao)
        lateinit var pendingSnap: SnapVerifyViewModel
        val pendingPhotoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            pendingSnap = SnapVerifyViewModel(engine, InventoryRepository(pendingPhotoGate))
            val a = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(pendingSnap.processImportedBitmap(a, pendingSnap.captureModelEpoch()))
        }
        await("pending-picker photo ready") { pendingSnap.uiState.value.canSaveResult }
        try {
            val detector = checkNotNull(pendingSnap.captureModelEpoch())
            instrumentation.runOnMainSync {
                check(pendingSnap.saveSession("QA pending picker photo $language", "") { pendingPhotoDone.complete(it) })
            }
            awaitGate(pendingPhotoGate)
            instrumentation.runOnMainSync { check(pendingSnap.beginPicker()) }
            pendingPhotoGate.resume.complete(Unit)
            val id = runBlocking { withTimeout(10_000) { pendingPhotoDone.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            instrumentation.runOnMainSync {
                check(pendingSnap.uiState.value.capturedBitmap == null)
                val original = pendingSnap.consumePicker()
                check(original == detector && pendingSnap.consumePicker() == null)
                val imported = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                check(pendingSnap.processImportedBitmap(imported, original))
            }
            await("photo result from retained picker") { pendingSnap.uiState.value.canSaveResult }
        } finally { pendingPhotoGate.resume.complete(Unit) }

        val pendingVideoGate = PausingDao(dao)
        lateinit var pendingVideo: VideoAuditViewModel
        val pendingVideoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            pendingVideo = VideoAuditViewModel(engine, InventoryRepository(pendingVideoGate))
            pendingVideo.setVideoUri(app, Uri.fromFile(shortVideo))
        }
        await("pending-picker video metadata") { pendingVideo.uiState.value.canStart }
        instrumentation.runOnMainSync { pendingVideo.startAudit(app) }
        await("pending-picker video ready", 45_000) { pendingVideo.uiState.value.canSave }
        try {
            val detector = checkNotNull(pendingVideo.captureModelEpoch())
            instrumentation.runOnMainSync {
                check(pendingVideo.saveSession("QA pending picker video $language", "") { pendingVideoDone.complete(it) })
            }
            awaitGate(pendingVideoGate)
            instrumentation.runOnMainSync { check(pendingVideo.beginPicker()) }
            pendingVideoGate.resume.complete(Unit)
            val id = runBlocking { withTimeout(10_000) { pendingVideoDone.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            instrumentation.runOnMainSync {
                check(pendingVideo.uiState.value.videoUri == null)
                val original = pendingVideo.consumePicker()
                check(original == detector && pendingVideo.consumePicker() == null)
                pendingVideo.setVideoUri(app, Uri.fromFile(longVideo), original)
            }
            await("video metadata from retained picker") { pendingVideo.uiState.value.canStart }
            check(pendingVideo.uiState.value.videoUri == Uri.fromFile(longVideo))
        } finally { pendingVideoGate.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language picker_survives_exact_saved_draft_clear")

        // A save can be committed while its Activity-scoped ViewModel is
        // cleared. Pause after the actual Room transaction, then clear the
        // ViewModelStore. Only the synthetic callback is observed; sync is off.
        class CommittedDao(private val real: InventoryDao) : InventoryDao by real {
            val committedSessionId = CompletableDeferred<Long>()
            val resume = CompletableDeferred<Unit>()
            override suspend fun saveFullSession(session: InventorySessionEntity, records: List<ShelfScanRecordEntity>): Long {
                val id = real.saveFullSession(session, records)
                this.committedSessionId.complete(id)
                resume.await()
                return id
            }
        }
        fun newOwner(): ViewModelStoreOwner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val photoOwner = newOwner()
        val committedPhotoDao = CommittedDao(dao)
        lateinit var clearSnap: SnapVerifyViewModel
        val clearPhotoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            clearSnap = ViewModelProvider(photoOwner, viewModelFactory {
                initializer { SnapVerifyViewModel(engine, InventoryRepository(committedPhotoDao)) }
            })[SnapVerifyViewModel::class.java]
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(clearSnap.processImportedBitmap(bitmap, clearSnap.captureModelEpoch()))
        }
        await("clear-photo ready") { clearSnap.uiState.value.canSaveResult }
        try {
            instrumentation.runOnMainSync {
                check(clearSnap.saveSession("QA committed photo $language", "") { clearPhotoDone.complete(it) })
            }
            val id = runBlocking { withTimeout(10_000) { committedPhotoDao.committedSessionId.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            instrumentation.runOnMainSync { photoOwner.viewModelStore.clear() }
            committedPhotoDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { clearPhotoDone.await() } } == id)
        } finally { committedPhotoDao.resume.complete(Unit) }
        val videoOwner = newOwner()
        val committedVideoDao = CommittedDao(dao)
        lateinit var clearVideo: VideoAuditViewModel
        val clearVideoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            clearVideo = ViewModelProvider(videoOwner, viewModelFactory {
                initializer { VideoAuditViewModel(engine, InventoryRepository(committedVideoDao)) }
            })[VideoAuditViewModel::class.java]
            clearVideo.setVideoUri(app, Uri.fromFile(shortVideo))
        }
        await("clear-video metadata") { clearVideo.uiState.value.canStart }
        instrumentation.runOnMainSync { clearVideo.startAudit(app) }
        await("clear-video ready", 45_000) { clearVideo.uiState.value.canSave }
        try {
            instrumentation.runOnMainSync {
                check(clearVideo.saveSession("QA committed video $language", "") { clearVideoDone.complete(it) })
            }
            val id = runBlocking { withTimeout(10_000) { committedVideoDao.committedSessionId.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            instrumentation.runOnMainSync { videoOwner.viewModelStore.clear() }
            committedVideoDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { clearVideoDone.await() } } == id)
        } finally { committedVideoDao.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language committed_save_callback_survives_owner_clear")

        // A second actual native frame in the same epoch, even with no
        // detection, must not be destructively reset by an older saved tally.
        val liveGate = PausingDao(dao)
        lateinit var delayedLive: LiveScanViewModel
        val liveDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            delayedLive = LiveScanViewModel(engine, InventoryRepository(liveGate))
            check(delayedLive.captureModelEpoch() == null)
            delayedLive.setLiveScreenEligible(Any(), true)
            delayedLive.admitInitialLiveOwner()
        }
        await("delayedLive explicitly admitted") { delayedLive.captureModelEpoch() != null }
        val pixels = ByteBuffer.allocateDirect(320 * 320 * 4).apply {
            repeat(320 * 320) { put(0x70.toByte()); put(0x70.toByte()); put(0x70.toByte()); put(0xff.toByte()) }
            rewind()
        }
        val sameEpoch = checkNotNull(delayedLive.captureModelEpoch())
        delayedLive.processRgbaFrame(pixels, 320, 320, 1280, 0, sameEpoch)
        check(delayedLive.uiState.value.canSaveLiveResult)
        instrumentation.runOnMainSync {
            delayedLive.togglePause()
            val frozen = delayedLive.uiState.value
            check(frozen.isPaused && frozen.canSaveLiveResult && !frozen.canSwitchBackend)
            check(!delayedLive.toggleBackend())
            check(engine.modelReady.value && delayedLive.captureModelEpoch() == sameEpoch)
            check(delayedLive.uiState.value == frozen)
            delayedLive.togglePause()
        }
        Log.i("ShelfPulseStartupQA", "startup=$language paused_valid_tally_blocks_backend_switch")
        try {
            instrumentation.runOnMainSync {
                delayedLive.saveSession("QA delayed live A $language", "", resetAfterSave = true) { liveDone.complete(it) }
            }
            awaitGate(liveGate)
            pixels.rewind()
            delayedLive.processRgbaFrame(pixels, 320, 320, 1280, 0, sameEpoch)
            val later = delayedLive.uiState.value
            check(later.canSaveLiveResult && delayedLive.captureModelEpoch() == sameEpoch)
            liveGate.resume.complete(Unit)
            val id = runBlocking { withTimeout(10_000) { liveDone.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            check(delayedLive.uiState.value == later)
        } finally { liveGate.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language delayed_live_save_preserved_later_native_frame")

        // A real Room commit must acknowledge the same detector frame even if
        // the operator changes a non-persisted presentation control after commit.
        val torchDao = CommittedDao(dao)
        lateinit var torchOwner: LiveScanViewModel
        val torchDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            torchOwner = LiveScanViewModel(engine, InventoryRepository(torchDao))
            check(torchOwner.captureModelEpoch() == null)
            torchOwner.setLiveScreenEligible(Any(), true)
            torchOwner.admitInitialLiveOwner()
        }
        await("torchOwner explicitly admitted") { torchOwner.captureModelEpoch() != null }
        val torchEpoch = checkNotNull(torchOwner.captureModelEpoch())
        pixels.rewind()
        torchOwner.processRgbaFrame(pixels, 320, 320, 1280, 0, torchEpoch)
        instrumentation.runOnMainSync {
            torchOwner.togglePause()
            check(torchOwner.saveSession("QA torch change $language", "", resetAfterSave = true) { torchDone.complete(it) })
        }
        try {
            val id = runBlocking { withTimeout(10_000) { torchDao.committedSessionId.await() } }
            check(sessions().any { it.id == id && it.syncStatus == "LOCAL_ONLY" })
            instrumentation.runOnMainSync { torchOwner.toggleTorch() }
            check(torchOwner.uiState.value.isTorchOn)
            torchDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { torchDone.await() } } == id)
            await("torch save guard released") { !torchOwner.saving.value }
            check(torchOwner.uiState.value.isTorchOn && !torchOwner.uiState.value.canSaveLiveResult)
            instrumentation.runOnMainSync { check(!torchOwner.saveSession("QA duplicate torch", "")) }
        } finally { torchDao.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language committed_live_tally_acknowledged_after_torch_change")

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

        // Finish and create a genuinely new Activity with the same ready
        // process. Unlike configuration recreation this gets a fresh owner.
        val warmActivity = launchFreshActivity()
        check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
        lateinit var warmOwner: LiveScanViewModel
        instrumentation.runOnMainSync { warmOwner = ViewModelProvider(warmActivity)[LiveScanViewModel::class.java] }
        check(warmOwner.captureModelEpoch() == null)
        clickTab(R.string.tab_live_scan)
        await("warm owner explicitly admitted") { warmOwner.captureModelEpoch() != null && warmOwner.ownsTracker.value }
        val warmEpoch = checkNotNull(warmOwner.captureModelEpoch())
        Log.i("ShelfPulseStartupQA", "startup=$language warm_owner_replacement_start")
        val nextActivity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) as MainActivity
        check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
        lateinit var nextOwner: LiveScanViewModel
        instrumentation.runOnMainSync { nextOwner = ViewModelProvider(nextActivity)[LiveScanViewModel::class.java] }
        check(nextOwner !== warmOwner && engine.modelReady.value)
        check(!warmActivity.isDestroyed && warmOwner.captureModelEpoch() == warmEpoch && nextOwner.captureModelEpoch() == null)
        check(!nextOwner.uiState.value.hasCertifiedTally && !nextOwner.uiState.value.canSaveLiveResult)
        clickTab(R.string.tab_history)
        check(device.wait(Until.hasObject(text(R.string.history_title)), 15_000))
        check(warmOwner.captureModelEpoch() == warmEpoch && engine.modelEpoch() == warmEpoch)
        Log.i("ShelfPulseStartupQA", "startup=$language nonlive_activity_preserves_existing_tracker")
        clickTab(R.string.tab_live_scan)
        await("replacement explicitly admitted") { nextOwner.captureModelEpoch() != null && nextOwner.ownsTracker.value }
        val nextEpoch = checkNotNull(nextOwner.captureModelEpoch())
        clickTab(R.string.tab_snap_verify)
        check(warmOwner.captureModelEpoch() == null && nextEpoch != warmEpoch)
        check(engine.runForModelEpoch(warmEpoch) { error("retired owner still mutates tracker") } == null)
        // Explicit Live now really opens CameraX; it may already have produced
        // a fresh frame. Verify the no-inherited-tally invariant before admission,
        // and reset any new real-camera tally after leaving Live for synthetic tests.
        device.waitForIdle()
        instrumentation.runOnMainSync { nextOwner.resetCounter() }
        check(!nextOwner.uiState.value.canSaveLiveResult)
        Log.i("ShelfPulseStartupQA", "startup=$language warm_new_activity_retires_old_tracker_owner")

        // Same-process recreation must preserve one-shot picker admission in
        // the retained ViewModel, never grant such a ticket to a new owner.
        val application = app.applicationContext as ShelfPulseApplication
        lateinit var retainedSnap: SnapVerifyViewModel
        val recreated = CompletableDeferred<MainActivity>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity && a !== nextActivity) recreated.complete(a)
            }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        instrumentation.runOnMainSync {
            retainedSnap = ViewModelProvider(nextActivity)[SnapVerifyViewModel::class.java]
            check(retainedSnap.beginPicker())
            application.registerActivityLifecycleCallbacks(callbacks)
            nextActivity.recreate()
        }
        val recreatedActivity = try { runBlocking { withTimeout(15_000) { recreated.await() } } }
            finally { instrumentation.runOnMainSync { application.unregisterActivityLifecycleCallbacks(callbacks) } }
        check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
        instrumentation.runOnMainSync {
            val owners = ViewModelProvider(recreatedActivity)
            check(owners[SnapVerifyViewModel::class.java] === retainedSnap)
            check(owners[LiveScanViewModel::class.java] === nextOwner)
            check(retainedSnap.consumePicker() == engine.detectorEpoch())
            check(retainedSnap.consumePicker() == null)
        }
        Log.i("ShelfPulseStartupQA", "startup=$language picker_ticket_retained_across_activity_recreation")

        // A complete ready (unpaused) tally remains a valid local-only review
        // if a separate live owner resets the tracker. Its photo/video picker tokens
        // stay bound to the detector, not to the previous tracking session.
        pixels.rewind()
        nextOwner.processRgbaFrame(pixels, 320, 320, 1280, 0, nextEpoch)
        check(nextOwner.uiState.value.canSaveLiveResult)
        lateinit var retainedVideo: VideoAuditViewModel
        val detector = checkNotNull(retainedSnap.captureModelEpoch())
        instrumentation.runOnMainSync {
            check(!nextOwner.uiState.value.isPaused)
            nextOwner.linkSku("QA-RETIRED-SKU", "Old test product", "Old test brand", 4, 1.0)
            retainedVideo = ViewModelProvider(recreatedActivity)[VideoAuditViewModel::class.java]
            check(retainedSnap.beginPicker())
            check(retainedVideo.beginPicker())
        }
        val frozen = nextOwner.uiState.value
        lateinit var competitor: LiveScanViewModel
        instrumentation.runOnMainSync {
            competitor = LiveScanViewModel(engine, InventoryRepository(dao))
            check(competitor.captureModelEpoch() == null)
            competitor.setLiveScreenEligible(Any(), true)
            competitor.admitInitialLiveOwner()
        }
        await("competitor explicitly admitted") { competitor.captureModelEpoch() != null }
        val competitorEpoch = checkNotNull(competitor.captureModelEpoch())
        await("first owner retired") { !nextOwner.ownsTracker.value && nextOwner.captureModelEpoch() == null }
        check(engine.detectorEpoch() == detector && engine.modelEpoch() != nextEpoch)
        check(engine.runForModelEpoch(nextEpoch) { error("retired live epoch entered tracker") } == null)
        check(nextOwner.uiState.value == frozen && nextOwner.canSaveRetiredTally())
        val catalogDao = application.database.productCatalogDao()
        val newerProduct = ProductCatalogEntity(barcode = "QA-RETIRED-SKU", name = "New test product",
            brand = "New test brand", expectedStock = 9, unitPrice = 2.0, updatedAt = 9876L)
        runBlocking { catalogDao.upsertProduct(newerProduct) }
        instrumentation.runOnMainSync {
            val photoToken = retainedSnap.consumePicker()
            val videoToken = retainedVideo.consumePicker()
            check(photoToken == detector && videoToken == detector)
            check(retainedSnap.consumePicker() == null && retainedVideo.consumePicker() == null)
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(retainedSnap.processImportedBitmap(bitmap, photoToken))
            retainedVideo.setVideoUri(app, Uri.fromFile(shortVideo), videoToken)
        }
        await("retained photo inference after tracker reset") { retainedSnap.uiState.value.canSaveResult }
        await("retained video metadata after tracker reset") { retainedVideo.uiState.value.canStart }
        Log.i("ShelfPulseStartupQA", "startup=$language detector_picker_survives_other_tracker_owner")

        pixels.rewind()
        competitor.processRgbaFrame(pixels, 320, 320, 1280, 0, competitorEpoch)
        val competing = competitor.uiState.value
        check(competing.canSaveLiveResult)
        clickTab(R.string.tab_live_scan)
        check(device.wait(Until.hasObject(text(R.string.live_owner_retired)), 15_000))
        val beforeRetiredSave = sessions().map { it.id }.toSet()
        checkNotNull(device.wait(Until.findObject(text(R.string.live_save_local).enabled(true)), 10_000)).click()
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_save).enabled(true)), 10_000)).click()
        await("retired ready tally committed") { nextOwner.uiState.value.isSaved && !nextOwner.saving.value }
        val committedRetired = sessions().filter { it.id !in beforeRetiredSave }
        check(committedRetired.size == 1 && committedRetired.single().syncStatus == "LOCAL_ONLY")
        check(committedRetired.single().totalCount == frozen.totalCountWithDepth)
        check(committedRetired.single().barcode == "QA-RETIRED-SKU")
        check(committedRetired.single().productName == "Old test product")
        check(runBlocking { catalogDao.getByBarcode(newerProduct.barcode) } == newerProduct)
        check(competitor.uiState.value == competing && competitor.captureModelEpoch() == competitorEpoch)
        instrumentation.runOnMainSync { check(!nextOwner.saveRetiredSession("QA duplicate retired", "")) }
        check(!nextOwner.canSaveRetiredTally())
        Log.i("ShelfPulseStartupQA", "startup=$language retired_unpaused_tally_saved_once_catalog_unchanged")
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_reset_counter)), 10_000)).click()
        await("explicit owner recovery") {
            nextOwner.ownsTracker.value && nextOwner.captureModelEpoch()?.let { it != competitorEpoch } == true &&
                competitor.captureModelEpoch() == null
        }
        check(engine.runForModelEpoch(competitorEpoch) { error("retired competing owner reached native") } == null)
        Log.i("ShelfPulseStartupQA", "startup=$language explicit_live_owner_recovery")
        // Separate foreground camera from these deterministic owned fixtures.
        clickTab(R.string.tab_snap_verify)

        // A successful local commit followed by a same-generation edit must
        // never leave that exact review eligible for another database insert.
        val editedPhotoDao = CommittedDao(dao)
        lateinit var editedPhoto: SnapVerifyViewModel
        val editedPhotoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            editedPhoto = SnapVerifyViewModel(engine, InventoryRepository(editedPhotoDao))
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(editedPhoto.processImportedBitmap(bitmap, editedPhoto.captureModelEpoch()))
        }
        await("edited photo ready") { editedPhoto.uiState.value.canCommitReview }
        try {
            instrumentation.runOnMainSync {
                editedPhoto.addManualMarker(0.5f, 0.5f)
                check(editedPhoto.saveSession("QA edit-revert committed photo $language", "") { editedPhotoDone.complete(it) })
            }
            val id = runBlocking { withTimeout(10_000) { editedPhotoDao.committedSessionId.await() } }
            instrumentation.runOnMainSync { editedPhoto.setDepthMultiplier(2) }
            editedPhotoDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { editedPhotoDone.await() } } == id)
            await("photo save completed") { editedPhoto.savingDrafts.value.isEmpty() }
            instrumentation.runOnMainSync {
                check(editedPhoto.uiState.value.depthMultiplier == 2)
                check(editedPhoto.uiState.value.lastSavedSessionId == id && editedPhoto.uiState.value.committedEarlierSnapshot)
                editedPhoto.setDepthMultiplier(1)
                check(!editedPhoto.saveSession("QA duplicate committed photo $language", ""))
                check(!editedPhoto.uiState.value.canCommitReview)
            }
            check(sessions().filter { it.shelfLocation == "QA edit-revert committed photo $language" }.map { it.id } == listOf(id))
            check(sessions().none { it.shelfLocation == "QA duplicate committed photo $language" })
        } finally { editedPhotoDao.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language committed_photo_generation_rejects_duplicate_after_edit")

        val editedVideoDao = CommittedDao(dao)
        lateinit var editedVideo: VideoAuditViewModel
        val editedVideoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            editedVideo = VideoAuditViewModel(engine, InventoryRepository(editedVideoDao))
            editedVideo.setVideoUri(app, Uri.fromFile(shortVideo))
        }
        await("edited video metadata") { editedVideo.uiState.value.canStart }
        instrumentation.runOnMainSync { editedVideo.startAudit(app) }
        await("edited video ready", 45_000) { editedVideo.uiState.value.canCommitReview }
        try {
            instrumentation.runOnMainSync {
                check(editedVideo.saveSession("QA edit-revert committed video $language", "") { editedVideoDone.complete(it) })
            }
            val id = runBlocking { withTimeout(10_000) { editedVideoDao.committedSessionId.await() } }
            instrumentation.runOnMainSync { editedVideo.setDepthMultiplier(2) }
            editedVideoDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { editedVideoDone.await() } } == id)
            await("video save completed") { editedVideo.savingDrafts.value.isEmpty() }
            instrumentation.runOnMainSync {
                check(editedVideo.uiState.value.depthMultiplier == 2)
                check(editedVideo.uiState.value.lastSavedSessionId == id && editedVideo.uiState.value.committedEarlierSnapshot)
                editedVideo.setDepthMultiplier(1)
                check(!editedVideo.saveSession("QA duplicate committed video $language", ""))
                check(!editedVideo.uiState.value.canCommitReview)
            }
            check(sessions().filter { it.shelfLocation == "QA edit-revert committed video $language" }.map { it.id } == listOf(id))
            check(sessions().none { it.shelfLocation == "QA duplicate committed video $language" })
        } finally { editedVideoDao.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language committed_video_generation_rejects_duplicate_after_edit")

        val editedLiveDao = CommittedDao(dao)
        lateinit var editedLive: LiveScanViewModel
        val editedLiveDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            editedLive = LiveScanViewModel(engine, InventoryRepository(editedLiveDao))
            check(editedLive.captureModelEpoch() == null)
            editedLive.setLiveScreenEligible(Any(), true)
            editedLive.admitInitialLiveOwner()
        }
        await("edited Live explicitly admitted") { editedLive.captureModelEpoch() != null }
        val editedEpoch = checkNotNull(editedLive.captureModelEpoch())
        pixels.rewind()
        editedLive.processRgbaFrame(pixels, 320, 320, 1280, 0, editedEpoch)
        check(editedLive.uiState.value.canSaveLiveResult)
        instrumentation.runOnMainSync {
            editedLive.togglePause()
            editedLive.linkSku("QA-EDITED-LIVE", "Original", null, 3, 1.0)
            check(editedLive.saveSession("QA edited live $language", "", resetAfterSave = true) { editedLiveDone.complete(it) })
        }
        try {
            val id = runBlocking { withTimeout(10_000) { editedLiveDao.committedSessionId.await() } }
            instrumentation.runOnMainSync {
                editedLive.setDepthMultiplier(2)
                editedLive.linkSku("QA-EDITED-LIVE", "Revised", null, 6, 2.0)
                editedLive.clearLinkedProduct()
                check(editedLive.uiState.value.depthMultiplier == 1 && editedLive.uiState.value.linkedProductName == "Original")
                check(!editedLive.saveSession("QA concurrent Live duplicate $language", ""))
            }
            editedLiveDao.resume.complete(Unit)
            check(runBlocking { withTimeout(10_000) { editedLiveDone.await() } } == id)
            await("edited live save completed") { !editedLive.saving.value }
            check(!editedLive.uiState.value.canSaveLiveResult)
            val persisted = sessions().single { it.id == id }
            check(persisted.productName == "Original" && persisted.depthMultiplier == 1)
            instrumentation.runOnMainSync { check(!editedLive.saveSession("QA concurrent Live duplicate $language", "")) }
            check(sessions().none { it.shelfLocation == "QA concurrent Live duplicate $language" })
        } finally { editedLiveDao.resume.complete(Unit) }
        Log.i("ShelfPulseStartupQA", "startup=$language pending_live_inventory_edits_blocked")

        // A deliberately injected persistence exception must not crash or
        // falsely mark the same generation as saved; a real retry commits once.
        class FailOnceDao(private val real: InventoryDao) : InventoryDao by real {
            private var fail = true
            override suspend fun saveFullSession(session: InventorySessionEntity, records: List<ShelfScanRecordEntity>): Long {
                if (fail) {
                    fail = false
                    throw IllegalStateException("Synthetic persistence failure")
                }
                return real.saveFullSession(session, records)
            }
        }
        lateinit var retryPhoto: SnapVerifyViewModel
        val retryPhotoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            retryPhoto = SnapVerifyViewModel(engine, InventoryRepository(FailOnceDao(dao)))
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(retryPhoto.processImportedBitmap(bitmap, retryPhoto.captureModelEpoch()))
        }
        await("retry photo ready") { retryPhoto.uiState.value.canCommitReview }
        val photoGeneration = retryPhoto.uiState.value.generation
        instrumentation.runOnMainSync { check(retryPhoto.saveSession("QA retry photo $language", "")) }
        await("photo failure surfaced") { retryPhoto.uiState.value.saveFailed && retryPhoto.savingDrafts.value.isEmpty() }
        check(retryPhoto.uiState.value.canCommitReview && retryPhoto.uiState.value.generation == photoGeneration)
        check(sessions().none { it.shelfLocation == "QA retry photo $language" })
        instrumentation.runOnMainSync {
            check(retryPhoto.saveSession("QA retry photo $language", "") { retryPhotoDone.complete(it) })
        }
        val retriedPhotoId = runBlocking { withTimeout(10_000) { retryPhotoDone.await() } }
        check(sessions().filter { it.shelfLocation == "QA retry photo $language" }.map { it.id } == listOf(retriedPhotoId))
        lateinit var retryVideo: VideoAuditViewModel
        val retryVideoDone = CompletableDeferred<Long>()
        instrumentation.runOnMainSync {
            retryVideo = VideoAuditViewModel(engine, InventoryRepository(FailOnceDao(dao)))
            retryVideo.setVideoUri(app, Uri.fromFile(shortVideo))
        }
        await("retry video metadata") { retryVideo.uiState.value.canStart }
        instrumentation.runOnMainSync { retryVideo.startAudit(app) }
        await("retry video ready", 45_000) { retryVideo.uiState.value.canCommitReview }
        val videoGeneration = retryVideo.uiState.value.generation
        instrumentation.runOnMainSync { check(retryVideo.saveSession("QA retry video $language", "")) }
        await("video failure surfaced") { retryVideo.uiState.value.saveFailed && retryVideo.savingDrafts.value.isEmpty() }
        check(retryVideo.uiState.value.canCommitReview && retryVideo.uiState.value.generation == videoGeneration)
        check(sessions().none { it.shelfLocation == "QA retry video $language" })
        instrumentation.runOnMainSync {
            check(retryVideo.saveSession("QA retry video $language", "") { retryVideoDone.complete(it) })
        }
        val retriedVideoId = runBlocking { withTimeout(10_000) { retryVideoDone.await() } }
        check(sessions().filter { it.shelfLocation == "QA retry video $language" }.map { it.id } == listOf(retriedVideoId))
        Log.i("ShelfPulseStartupQA", "startup=$language persistence_failure_retry_commits_once")

        // A real certified tally in the Activity's retained owner survives a
        // failed reload initiated by a newly active competing owner.
        clickTab(R.string.tab_live_scan)
        instrumentation.runOnMainSync { nextOwner.recoverRetiredOwner() }
        await("Activity owner regained tracker") { nextOwner.captureModelEpoch() != null }
        val historicalEpoch = checkNotNull(nextOwner.captureModelEpoch())
        pixels.rewind()
        nextOwner.processRgbaFrame(pixels, 320, 320, 1280, 0, historicalEpoch)
        instrumentation.runOnMainSync {
            nextOwner.togglePause()
            nextOwner.linkSku("QA-RETIRED-SKU", "Historical", "Old", 4, 1.0)
            nextOwner.setDepthMultiplier(2)
        }
        val historical = nextOwner.uiState.value
        check(historical.hasCertifiedTally && !historical.isSaved && historical.isPaused)
        lateinit var failingOwner: LiveScanViewModel
        instrumentation.runOnMainSync {
            failingOwner = LiveScanViewModel(engine, InventoryRepository(dao))
            check(failingOwner.captureModelEpoch() == null)
            failingOwner.setLiveScreenEligible(Any(), true)
            failingOwner.admitInitialLiveOwner()
        }
        await("failingOwner explicitly admitted") { failingOwner.captureModelEpoch() != null }
        check(failingOwner.captureModelEpoch() != null)
        param.writeText("0\n")
        check(!engine.setBackend(false) && !engine.modelReady.value)
        await("certified historical tally detached") { nextOwner.uiState.value.isDetachedReview }
        check(nextOwner.captureModelEpoch() == null && !nextOwner.uiState.value.canSaveLiveResult)
        check(nextOwner.uiState.value.totalCountWithDepth == historical.totalCountWithDepth)
        clickTab(R.string.tab_live_scan)
        check(device.wait(Until.hasObject(text(R.string.live_model_retired)), 15_000))
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
        val beforeFailSave = sessions().map { it.id }.toSet()
        checkNotNull(device.wait(Until.findObject(text(R.string.live_save_local).enabled(true)), 10_000)).click()
        checkNotNull(device.wait(Until.findObject(text(R.string.btn_save).enabled(true)), 10_000)).click()
        await("detached failed-model tally saved") { nextOwner.uiState.value.isSaved && !nextOwner.saving.value }
        val detached = sessions().filter { it.id !in beforeFailSave }
        check(detached.size == 1 && detached.single().syncStatus == "LOCAL_ONLY")
        check(detached.single().totalCount == historical.totalCountWithDepth)
        check(detached.single().productName == "Historical")
        check(runBlocking { catalogDao.getByBarcode(newerProduct.barcode) } == newerProduct)
        check(!engine.modelReady.value)
        instrumentation.runOnMainSync { check(!nextOwner.saveRetiredSession("QA duplicate detached", "")) }
        Log.i("ShelfPulseStartupQA", "startup=$language failed_detector_certified_tally_saved_locally")
        checkNotNull(device.wait(Until.findObject(text(R.string.model_retry).enabled(true)), 10_000)).click()
        await("detector recovered without resuming historical tally", 45_000) {
            engine.modelReady.value && nextOwner.uiState.value.isDetachedReview && nextOwner.captureModelEpoch() == null
        }
        // The recovered model changes the surrounding Compose state. Re-query
        // the reset control if its Accessibility node becomes stale before
        // click dispatch, without repeating a successfully dispatched click.
        val resetDeadline = SystemClock.uptimeMillis() + 15_000
        var resetDispatched = false
        while (!resetDispatched && SystemClock.uptimeMillis() < resetDeadline) {
            if (!nextOwner.uiState.value.isDetachedReview && nextOwner.captureModelEpoch() != null) {
                error("Historical review reset before explicit user action")
            }
            val reset = device.findObject(text(R.string.btn_reset_counter).enabled(true))
            if (reset != null) {
                try {
                    reset.click()
                    resetDispatched = true
                } catch (_: androidx.test.uiautomator.StaleObjectException) {
                    // The framework could not resolve the node before clicking.
                }
            }
            if (!resetDispatched) SystemClock.sleep(100)
        }
        check(resetDispatched) { "Could not dispatch explicit historical review reset" }
        await("explicit reset after historical review") { !nextOwner.uiState.value.isDetachedReview && nextOwner.captureModelEpoch() != null }
        Log.i("ShelfPulseStartupQA", "startup=$language detached_review_requires_explicit_reset_after_retry")

        // Another complete native tally is retained across a failure and immediate
        // successful detector replacement, without relying on a composed false state.
        clickTab(R.string.tab_snap_verify)

        // Invoke the same production click/lifecycle gate in a single main
        // dispatch, without any composition or actual camera click between.
        // Hold the native monitor so the first claim cannot run before leave.
        val rapidToken = Any()
        val ownerBeforeRapid = engine.liveOwnerChanges.value
        val rapidEntered = CountDownLatch(1)
        val rapidRelease = CountDownLatch(1)
        val rapidPool = Executors.newSingleThreadExecutor()
        lateinit var rapid: LiveScanViewModel
        val rapidEpoch = checkNotNull(engine.modelEpoch())
        try {
            val blocked = rapidPool.submit<Boolean?> {
                engine.runForModelEpoch(rapidEpoch) {
                    rapidEntered.countDown()
                    check(rapidRelease.await(10, TimeUnit.SECONDS))
                    true
                }
            }
            check(rapidEntered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                rapid = LiveScanViewModel(engine, InventoryRepository(dao))
                fun reconcile(tab: NavigationTab, ready: Boolean = true, permitted: Boolean = true, started: Boolean = true) {
                    reconcileLiveScreenAdmission(tab, ready, permitted, started,
                        { rapid.setLiveScreenEligible(rapidToken, it) }, rapid::admitInitialLiveOwner)
                }
                reconcile(NavigationTab.LIVE_SCAN, permitted = false)
                check(!rapid.recoveringOwner.value)
                reconcile(NavigationTab.LIVE_SCAN, started = false)
                check(!rapid.recoveringOwner.value)
                reconcile(NavigationTab.LIVE_SCAN, ready = false)
                check(!rapid.recoveringOwner.value)
                reconcile(NavigationTab.LIVE_SCAN)
                check(rapid.recoveringOwner.value)
                reconcile(NavigationTab.SNAP_VERIFY)
                check(!rapid.recoveringOwner.value)
                reconcile(NavigationTab.LIVE_SCAN)
                check(rapid.recoveringOwner.value)
                reconcile(NavigationTab.LIVE_SCAN) // repeat effect; no second claim
                check(engine.liveOwnerChanges.value == ownerBeforeRapid)
            }
            rapidRelease.countDown()
            check(blocked.get(5, TimeUnit.SECONDS) == true)
            await("rapid same-composition re-entry claimed exactly once") {
                rapid.captureModelEpoch() != null && !rapid.recoveringOwner.value
            }
            check(engine.liveOwnerChanges.value == ownerBeforeRapid + 1)
            instrumentation.runOnMainSync {
                reconcileLiveScreenAdmission(NavigationTab.SNAP_VERIFY, true, true, true,
                    { rapid.setLiveScreenEligible(rapidToken, it) }, rapid::admitInitialLiveOwner)
            }
        } finally {
            rapidRelease.countDown()
            rapidPool.shutdownNow()
        }
        Log.i("ShelfPulseStartupQA", "startup=$language rapid_live_roundtrip_readmits_once")

        lateinit var prior: LiveScanViewModel
        instrumentation.runOnMainSync {
            prior = LiveScanViewModel(engine, InventoryRepository(dao))
            prior.setLiveScreenEligible(Any(), true)
            prior.admitInitialLiveOwner()
        }
        await("prior explicitly admitted") { prior.captureModelEpoch() != null }
        val priorEpoch = checkNotNull(prior.captureModelEpoch())
        pixels.rewind()
        prior.processRgbaFrame(pixels, 320, 320, 1280, 0, priorEpoch)
        instrumentation.runOnMainSync { prior.togglePause() }
        val priorCertified = prior.uiState.value
        check(priorCertified.hasCertifiedTally && !priorCertified.isSaved)
        lateinit var replacement: LiveScanViewModel
        instrumentation.runOnMainSync {
            replacement = LiveScanViewModel(engine, InventoryRepository(dao))
            replacement.setLiveScreenEligible(Any(), true)
            replacement.admitInitialLiveOwner()
        }
        await("replacement admitted") { replacement.captureModelEpoch() != null }
        val oldDetector = checkNotNull(engine.detectorEpoch())
        param.writeText("0\n")
        check(!engine.setBackend(false))
        app.assets.open("models/model.ncnn.param").use { input -> param.outputStream().use { input.copyTo(it) } }
        check(engine.initialize(param.absolutePath, bin.absolutePath, useGpu = false))
        check(engine.modelReady.value && engine.detectorEpoch() != oldDetector)
        val reconciled = com.shelfpulse.ai.ui.viewmodel.reconcileCertifiedDetector(priorCertified, engine.detectorEpoch())
        check(reconciled.isDetachedReview && reconciled.totalCountWithDepth == priorCertified.totalCountWithDepth)
        // Save admission also reconciles, even if this standalone ViewModel
        // received neither a Compose effect nor the intermediate false value.
        instrumentation.runOnMainSync { check(prior.saveRetiredSession("QA missed detector transition $language", "")) }
        await("old certification committed after recovery") { prior.uiState.value.isSaved && !prior.saving.value }
        check(sessions().single { it.shelfLocation == "QA missed detector transition $language" }.syncStatus == "LOCAL_ONLY")
        check(prior.captureModelEpoch() == null && engine.modelReady.value)
        instrumentation.runOnMainSync { check(!prior.saveRetiredSession("QA duplicate missed transition $language", "")) }
        Log.i("ShelfPulseStartupQA", "startup=$language recovered_detector_old_tally_saved_once")

        // A confirmed Live save can outlive its ViewModel while an independent
        // real Video Audit claims the single native tracker. A newer catalog
        // entry saved after admission must not be overwritten by old history.
        val lateLiveOwner = newOwner()
        val lateLiveGate = PausingDao(dao)
        val lateLiveDone = CompletableDeferred<Long>()
        lateinit var lateLive: LiveScanViewModel
        lateinit var concurrentVideo: VideoAuditViewModel
        val barcode = "QA-LATE-LIVE-$language"
        instrumentation.runOnMainSync {
            lateLive = ViewModelProvider(lateLiveOwner, viewModelFactory {
                initializer { LiveScanViewModel(engine, InventoryRepository(lateLiveGate, catalogDao)) }
            })[LiveScanViewModel::class.java]
            lateLive.setLiveScreenEligible(Any(), true)
            lateLive.admitInitialLiveOwner()
            concurrentVideo = VideoAuditViewModel(engine, InventoryRepository(dao, catalogDao))
            concurrentVideo.setVideoUri(app, Uri.fromFile(longVideo))
        }
        await("late Live explicitly admitted") { lateLive.captureModelEpoch() != null }
        await("concurrent video metadata") { concurrentVideo.uiState.value.canStart }
        val lateLiveEpoch = checkNotNull(lateLive.captureModelEpoch())
        val sharedDetector = checkNotNull(engine.detectorEpoch())
        pixels.rewind()
        lateLive.processRgbaFrame(pixels, 320, 320, 1280, 0, lateLiveEpoch)
        instrumentation.runOnMainSync {
            lateLive.togglePause()
            lateLive.linkSku(barcode, "Historical Live name", null, 3, 1.0)
            check(lateLive.saveSession("QA old Live during Video $language", "", initialSyncStatus = "QUEUED",
                resetAfterSave = true, syncConnectionId = "fixture-old-destination-$language",
                syncRecipientLabel = "https://old.example.invalid (GENERIC_WEBHOOK) #fixture") { lateLiveDone.complete(it) })
        }
        try {
            awaitGate(lateLiveGate)
            // A later confirmed edit with a deliberately earlier wall clock.
            val catalogRepository = InventoryRepository(dao, catalogDao)
            val newerConfirmation = com.shelfpulse.ai.data.repository.processCatalogWriteFence.confirm(100L)
            val replacementProduct = ProductCatalogEntity(barcode = barcode, name = "Newer catalog name",
                brand = "New test brand", expectedStock = 9, unitPrice = 2.0, updatedAt = newerConfirmation.wallTimeMs)
            check(runBlocking { catalogRepository.upsertProductFromReview(replacementProduct, newerConfirmation) })
            instrumentation.runOnMainSync {
                lateLiveOwner.viewModelStore.clear()
                concurrentVideo.startAudit(app)
            }
            await("video claimed a fresh tracked epoch") {
                engine.modelEpoch()?.let { it != lateLiveEpoch } == true &&
                    engine.detectorEpoch() == sharedDetector
            }
            val videoEpoch = checkNotNull(engine.modelEpoch())
            lateLiveGate.resume.complete(Unit)
            val saved = runBlocking { withTimeout(15_000) { lateLiveDone.await() } }
            val oldSaved = sessions().single { it.id == saved }
            check(oldSaved.productName == "Historical Live name" && oldSaved.syncStatus == "QUEUED" &&
                oldSaved.syncConnectionId == "fixture-old-destination-$language" &&
                oldSaved.syncRecipientLabel == "https://old.example.invalid (GENERIC_WEBHOOK) #fixture")
            // Synthetic replacement config, fake transport: a late confirmed old
            // Live row must be held and never use this new connection.
            val fakeReplacement = com.shelfpulse.ai.data.sync.SyncPreferenceState(
                com.shelfpulse.ai.data.sync.SyncConfig(enabled = true, endpointUrl = "https://example.invalid/new"),
                "fixture-new-destination-$language")
            runBlocking {
                com.shelfpulse.ai.data.sync.processBoundSync(
                    loadState = { fakeReplacement },
                    loadRows = catalogRepository::getPendingSyncSessions,
                    claim = { row, binding -> catalogRepository.claimQueuedSync(row.id, binding, row.syncRevision) },
                    finish = { row, status, time -> catalogRepository.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time) },
                    send = { _, _ -> error("A replacement connection received an old approved row") }
                )
            }
            check(sessions().single { it.id == saved }.let { it.syncStatus == "HELD" && it.syncRecipientLabel == oldSaved.syncRecipientLabel })
            check(lateLive.uiState.value.isSaved && lateLive.captureModelEpoch() == null)
            check(engine.modelEpoch() == videoEpoch && engine.detectorEpoch() == sharedDetector)
            check(runBlocking { catalogDao.getByBarcode(barcode) } == replacementProduct)
            await("video audit completed using its own tracker", 60_000) { !concurrentVideo.uiState.value.isAuditing }
            check(concurrentVideo.uiState.value.canSave && concurrentVideo.uiState.value.currentFrame == concurrentVideo.uiState.value.totalFrames)
            check(sessions().count { it.shelfLocation == "QA old Live during Video $language" } == 1)
            val duplicate = replacementProduct.copy(name = "Tied rejected")
            check(!runBlocking { catalogRepository.upsertProductFromReview(duplicate, newerConfirmation) })
            check(runBlocking { catalogDao.getByBarcode(barcode) } == replacementProduct)
        } finally {
            lateLiveGate.resume.complete(Unit)
            instrumentation.runOnMainSync { concurrentVideo.cancelAudit() }
            runBlocking { withTimeout(10_000) { concurrentVideo.awaitRetiredAudit() } }
        }
        Log.i("ShelfPulseStartupQA", "startup=$language video_tracker_and_new_catalog_survive_late_live_save")

        // An uncertified Live session must recover even if a transient failed
        // readiness value is conflated. Old frames never use the new detector.
        lateinit var uncertified: LiveScanViewModel
        instrumentation.runOnMainSync {
            uncertified = LiveScanViewModel(engine, InventoryRepository(dao))
            uncertified.setLiveScreenEligible(Any(), true)
            uncertified.admitInitialLiveOwner()
        }
        await("uncertified owner admitted") { uncertified.captureModelEpoch() != null }
        val staleUncertifiedEpoch = checkNotNull(uncertified.captureModelEpoch())
        check(!uncertified.uiState.value.hasCertifiedTally)
        param.writeText("0\n")
        check(!engine.setBackend(false))
        app.assets.open("models/model.ncnn.param").use { input -> param.outputStream().use { input.copyTo(it) } }
        check(engine.initialize(param.absolutePath, bin.absolutePath, useGpu = false))
        val recoveredEpoch = checkNotNull(uncertified.captureModelEpoch())
        check(recoveredEpoch != staleUncertifiedEpoch)
        check(uncertified.uiState.value.cumulativeTrackCount == 0 && !uncertified.uiState.value.canSaveLiveResult)
        pixels.rewind()
        uncertified.processRgbaFrame(pixels, 320, 320, 1280, 0, staleUncertifiedEpoch)
        check(!uncertified.uiState.value.canSaveLiveResult)
        pixels.rewind()
        uncertified.processRgbaFrame(pixels, 320, 320, 1280, 0, recoveredEpoch)
        check(uncertified.uiState.value.canSaveLiveResult && uncertified.uiState.value.validatedDetectorEpoch == engine.detectorEpoch())
        Log.i("ShelfPulseStartupQA", "startup=$language uncertified_live_rebinds_after_detector_replacement")

        // One Activity sees a genuine failure, then another process-wide
        // initialization (performed by this test's native fixture) recovers
        // the engine. The old Activity must not require a redundant Retry.
        param.writeText("0\n")
        check(!engine.setBackend(false))
        val staleActivity = launchFreshActivity()
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 45_000))
        check(!engine.modelReady.value && !staleActivity.isDestroyed)
        app.assets.open("models/model.ncnn.param").use { input -> param.outputStream().use { input.copyTo(it) } }
        check(engine.initialize(param.absolutePath, bin.absolutePath, useGpu = false))
        check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
        check(!device.hasObject(text(R.string.model_init_failed_title)) && !staleActivity.isDestroyed)
        Log.i("ShelfPulseStartupQA", "startup=$language failed_activity_accepts_process_recovery_without_retry")


    }
}
