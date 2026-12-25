package com.shelfpulse.ai

import android.app.LocaleManager
import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.AtomicReference
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.backup.PortableInventoryArchive
import com.shelfpulse.ai.data.backup.PortableInventoryMetadataCodec
import com.shelfpulse.ai.data.backup.PortablePhoto
import com.shelfpulse.ai.data.sync.HttpSyncConnector
import com.shelfpulse.ai.data.sync.SyncConfig
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.data.sync.processPreparedBoundSync
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.util.LocaleHelper
import com.shelfpulse.ai.ui.viewmodel.BackupPhase
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.PortableBackupViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * One Arabic end-to-end offline workflow on the exact combined production
 * tree: actual short MP4, actual Live ownership and explicit local save, real
 * Room prepared sync with synthetic transport, and actual encrypted backup
 * preparation. No remote call, restore, physical-device or detection-accuracy claim.
 */
@RunWith(AndroidJUnit4::class)
class IntegratedInventoryFlowFixtureTest {
    @Test fun completedVideoToLocalSaveUncertainRecipientAndVerifiedBackup(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val db = app.database
        val dao = db.inventoryDao()
        val portable = db.portableInventoryDao()
        val repository = app.repository
        val prefs = SyncPreferences(app)
        check(portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
            portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L)
        check(prefs.clearSyncCredentials().isSuccess)
        val disabled = prefs.readState()
        check(disabled.issue == null && !disabled.config.enabled)
        val locales = LocaleList.forLanguageTags("ar")
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val localized = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocales(locales) }
        )
        val device = UiDevice.getInstance(instrumentation)
        fun label(id: Int) = localized.getString(id)
        fun text(id: Int) = By.text(label(id)).pkg(app.packageName)
        fun swipe(down: Boolean) {
            val x = device.displayWidth / 2
            val low = device.displayHeight * 66 / 100
            val high = device.displayHeight * 38 / 100
            check(device.swipe(x, if (down) low else high, x, if (down) high else low, 18))
            SystemClock.sleep(200)
        }
        fun click(id: Int) {
            repeat(10) { attempt ->
                var node = device.wait(Until.findObject(text(id)), 1_000)
                while (node != null && !node.isClickable) node = node.parent
                if (node != null && node.isEnabled && !node.visibleBounds.isEmpty) {
                    node.click()
                    return
                }
                swipe(attempt < 4)
            }
            error("Integrated flow action unavailable: resource=$id")
        }
        suspend fun await(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
            try { withTimeout(timeoutMs) { while (!predicate()) delay(50) } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("Timeout: $label", failure) }
        }
        // Material NavigationBarItem exposes selectable semantics; the
        // localized label may not itself be clickable and an already-selected
        // tab need not expose a redundant action. Resolve both text/icon
        // semantics and prove the destination selection after a real tap.
        fun navNodes(id: Int): List<UiObject2> {
            val value = label(id)
            return device.findObjects(By.text(value).pkg(app.packageName)) +
                device.findObjects(By.desc(value).pkg(app.packageName))
        }
        fun navSelected(id: Int): Boolean = navNodes(id).any { node ->
            var candidate: UiObject2? = node
            var selected = false
            while (candidate != null) {
                if (candidate.isSelected && !candidate.visibleBounds.isEmpty) {
                    selected = true
                    break
                }
                candidate = candidate.parent
            }
            selected
        }
        suspend fun selectTab(id: Int) {
            check(id in setOf(R.string.tab_snap_verify, R.string.tab_video_audit,
                R.string.tab_live_scan, R.string.tab_history))
            if (navSelected(id)) return
            var tapped = false
            await("visible localized navigation item $id") {
                val visible = navNodes(id).filter { !it.visibleBounds.isEmpty && it.isEnabled }
                for (node in visible) {
                    var action: UiObject2? = node
                    while (action != null && !action.isClickable) action = action.parent
                    if (action != null && action.isEnabled && !action.visibleBounds.isEmpty) {
                        action.click()
                        tapped = true
                        break
                    }
                }
                // The already-verified bilingual startup fixture taps the
                // exact visible navigation label directly when Compose places
                // the selectable role on its enclosing layout. This is a
                // targeted UI node, not a screen-coordinate guess.
                if (!tapped && visible.isNotEmpty()) {
                    visible.first().click()
                    tapped = true
                }
                tapped
            }
            await("selected navigation item $id", 15_000) { navSelected(id) }
        }
        fun passwords(): List<UiObject2> {
            val selector = By.clazz("android.widget.EditText").pkg(app.packageName)
            repeat(8) {
                val nodes = device.findObjects(selector).filter { !it.visibleBounds.isEmpty }.sortedBy { it.visibleBounds.top }
                if (nodes.size == 2) return nodes
                swipe(true)
            }
            error("Two backup passphrase fields unavailable")
        }
        val engine = app.nativeEngine
        val short = File(app.cacheDir, "synthetic-short.mp4")
        check(short.isFile && short.length() > 0)
        val phrase = "synthetic-integrated-backup-phrase"
        val config = SyncConfig(enabled = true,
            endpointUrl = "https://integrated.example.invalid/private-integrated-path",
            bearerToken = "integrated-token-synthetic-917", autoSyncOnSave = false)
        var activity: MainActivity? = null
        var videoForCleanup: VideoAuditViewModel? = null
        val latestResumed = AtomicReference<MainActivity?>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity) latestResumed.set(a)
            }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a is MainActivity) latestResumed.compareAndSet(a, null)
            }
        }
        instrumentation.runOnMainSync { app.registerActivityLifecycleCallbacks(callbacks) }
        try {
            activity = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ) as MainActivity
            lateinit var video: VideoAuditViewModel
            lateinit var live: LiveScanViewModel
            lateinit var backup: PortableBackupViewModel
            // Do not infer model readiness, active tab or language from one
            // accessibility selector. Explicitly verify each indispensable
            // production condition before selecting the Snap controls.
            val english = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocales(LocaleList.forLanguageTags("en")) }
            )
            fun present(id: Int, useEnglish: Boolean = false): Boolean {
                val value = (if (useEnglish) english else localized).getString(id)
                return device.hasObject(By.text(value).pkg(app.packageName)) ||
                    device.hasObject(By.desc(value).pkg(app.packageName))
            }
            fun actionVisible(id: Int): Boolean {
                val value = label(id)
                val nodes = device.findObjects(By.desc(value).pkg(app.packageName)) +
                    device.findObjects(By.text(value).pkg(app.packageName))
                return nodes.any { node ->
                    if (node.visibleBounds.isEmpty) false else {
                        var action: UiObject2? = node
                        while (action != null && !action.isClickable &&
                            action.className != "android.widget.Button") action = action.parent
                        action?.let { it.isEnabled && it.isClickable && !it.visibleBounds.isEmpty } == true
                    }
                }
            }
            fun cameraGranted() = app.checkSelfPermission(android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            fun activeArabic(requireArabic: Boolean = true): Boolean {
                var ready = false
                instrumentation.runOnMainSync {
                    val active = latestResumed.get()
                    ready = active != null && !active.isDestroyed &&
                        active.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        (!requireArabic || active.resources.configuration.locales.get(0).language == "ar")
                }
                return ready
            }
            fun frameworkArabic() = localeManager.applicationLocales.let {
                !it.isEmpty && it.get(0).language == "ar"
            }
            fun readinessEvidence(): String =
                "foreground=${device.currentPackageName == app.packageName} " +
                    "active=${activeArabic(false)} activityAR=${activeArabic()} platformAR=${frameworkArabic()} " +
                    "delegateAR=${LocaleHelper.isArabic()} permission=${cameraGranted()} " +
                    "modelReady=${engine.modelReady.value} detector=${engine.detectorEpoch() != null} " +
                    "navAR=${present(R.string.tab_snap_verify)} navEN=${present(R.string.tab_snap_verify, true)} " +
                    "snapSelected=${navSelected(R.string.tab_snap_verify)} " +
                    "importAR=${present(R.string.btn_import_photo)} importEN=${present(R.string.btn_import_photo, true)} " +
                    "captureAR=${present(R.string.btn_capture)} importAction=${actionVisible(R.string.btn_import_photo)} " +
                    "loading=${present(R.string.model_loading) || present(R.string.model_loading, true)} " +
                    "modelFailed=${present(R.string.model_init_failed_title) || present(R.string.model_init_failed_title, true)} " +
                    "modelMissing=${present(R.string.model_missing_title) || present(R.string.model_missing_title, true)} " +
                    "permissionScreen=${present(R.string.camera_permission_required) || present(R.string.camera_permission_required, true)}"
            try {
                await("app foreground and resumed Activity") {
                    device.currentPackageName == app.packageName && activeArabic(false)
                }
                check(cameraGranted()) { "Camera permission was not granted to the disposable app" }
                // Exercise the actual in-app language setter after an AppCompat
                // Activity is resumed. Platform locale changes can recreate the
                // Activity, so never keep using the first returned instance.
                instrumentation.runOnMainSync { LocaleHelper.setLanguage("ar") }
                await("active Arabic Activity and navigation", 40_000) {
                    activeArabic() && present(R.string.tab_snap_verify) && present(R.string.tab_video_audit)
                }
                instrumentation.runOnMainSync {
                    val current = requireNotNull(latestResumed.get())
                    check(!current.isDestroyed && current.resources.configuration.locales.get(0).language == "ar")
                    activity = current
                    val owners = ViewModelProvider(current)
                    video = owners[VideoAuditViewModel::class.java]
                    videoForCleanup = video
                    live = owners[LiveScanViewModel::class.java]
                    backup = owners[PortableBackupViewModel::class.java]
                }
                // Model startup is independent of tab selection. If Snap
                // controls are already present, do not tap the selected tab.
                await("native detector startup", 60_000) {
                    check(!present(R.string.model_init_failed_title) && !present(R.string.model_missing_title)) {
                        "Production model startup displayed a failure"
                    }
                    engine.modelReady.value && engine.detectorEpoch() != null
                }
                if (!actionVisible(R.string.btn_import_photo) || !actionVisible(R.string.btn_capture))
                    selectTab(R.string.tab_snap_verify)
                // Empty Snap uses localized icon semantics; a visible Text
                // action is also legitimate per the existing screen source.
                await("visible enabled Arabic Snap import and capture actions") {
                    actionVisible(R.string.btn_import_photo) && actionVisible(R.string.btn_capture)
                }
                check(device.currentPackageName == app.packageName && activeArabic() && engine.modelReady.value)
                Log.i("ShelfPulseIntegratedQA", "integrated_startup_real_arabic_snap_verified")
            } catch (failure: Throwable) {
                // Only known boolean control probes, never raw hierarchy text,
                // paths, screenshots, credentials or inventory contents.
                val evidence = runCatching { readinessEvidence() }.getOrDefault("known-control probes unavailable")
                Log.e("ShelfPulseIntegratedQA", "integrated_startup_evidence " + evidence)
                throw AssertionError("Integrated startup failed; $evidence", failure)
            }
            val detector = requireNotNull(engine.detectorEpoch())
            selectTab(R.string.tab_video_audit)
            check(device.wait(Until.hasObject(text(R.string.btn_import_video)), 15_000))
            instrumentation.runOnMainSync { video.setVideoUri(app, Uri.fromFile(short)) }
            await("real MP4 metadata") { video.uiState.value.canStart }
            click(R.string.btn_start_audit)
            await("complete short MP4", 60_000) { !video.uiState.value.isAuditing && video.uiState.value.canSave }
            withTimeout(15_000) { video.awaitRetiredAudit() }
            val review = video.uiState.value
            assertEquals(VideoAuditStatus.COMPLETE, review.auditStatus)
            assertEquals(review.totalFrames, review.currentFrame)
            assertTrue(review.totalFrames > 0)
            checkNotNull(review.currentPreviewBitmap)
            val completedEpoch = requireNotNull(engine.modelEpoch())
            assertNull(engine.activeVideoTrackerEpoch.value)
            assertEquals(0L, portable.countRestoreSessions())

            // The same Activity can now start Live without resetting or
            // implicitly saving the completed Video review.
            selectTab(R.string.tab_live_scan)
            await("Live after real Video release") { live.captureModelEpoch() != null }
            assertNotEquals(completedEpoch, live.captureModelEpoch())
            assertEquals(detector, engine.detectorEpoch())
            assertEquals(review, video.uiState.value)
            assertEquals(0L, portable.countRestoreSessions())
            selectTab(R.string.tab_video_audit)
            // The normal unchanged-draft save clears that exact review
            // (new IDLE generation). lastSavedSessionId is reserved for an
            // earlier committed snapshot when concurrent edits are retained.
            // Prove the actual row and photo, not an impossible isSaved flag.
            val saved = try {
                click(R.string.btn_save_session)
                check(device.wait(Until.hasObject(text(R.string.dialog_session_title)), 15_000))
                click(R.string.btn_save)
                check(device.wait(Until.gone(text(R.string.dialog_session_title)), 15_000)) {
                    "Explicit save dialog did not close"
                }
                await("committed unchanged Video draft cleared") {
                    val state = video.uiState.value
                    check(!state.saveFailed) { "Production Video save reported a failure" }
                    state.generation == review.generation + 1 &&
                        state.auditStatus == VideoAuditStatus.IDLE && state.videoUri == null &&
                        !state.canCommitReview && video.savingDrafts.value.isEmpty()
                }
                assertFalse(video.uiState.value.isSaved)
                assertNull(video.uiState.value.lastSavedSessionId)
                val rows = withTimeout(5_000) { repository.allSessions.first() }
                assertEquals(1, rows.size)
                val row = rows.single()
                assertEquals("VIDEO_AUDIT", row.mode)
                assertEquals(review.totalCountWithDepth, row.totalCount)
                assertEquals("LOCAL_ONLY", row.syncStatus)
                assertEquals(1L, portable.countRestoreSessions())
                assertEquals(review.verifiedRecords.size.toLong(), portable.countRestoreRecords())
                val linked = File(requireNotNull(row.photoPath) { "Committed Video row has no linked photo" })
                check(linked.isFile && linked.length() > 0) { "Linked Video photo missing or empty" }
                row
            } catch (failure: Throwable) {
                val state = video.uiState.value
                val evidence = runCatching {
                    val rows = withTimeout(5_000) { repository.allSessions.first() }
                    "status=${state.auditStatus} nextGeneration=${state.generation == review.generation + 1} " +
                        "uriCleared=${state.videoUri == null} isSaved=${state.isSaved} " +
                        "savedMarker=${state.lastSavedSessionId != null} saveFailed=${state.saveFailed} " +
                        "pendingSaves=${video.savingDrafts.value.size} sessions=${rows.size} " +
                        "records=${portable.countRestoreRecords()} linkedPhoto=${rows.singleOrNull()?.photoPath != null} " +
                        "dialogVisible=${device.hasObject(text(R.string.dialog_session_title))}"
                }.getOrDefault("post-save known-state probes unavailable")
                Log.e("ShelfPulseIntegratedQA", "integrated_save_evidence " + evidence)
                throw AssertionError("Integrated explicit save failed; $evidence", failure)
            }
            val savedId = saved.id
            val photoPath = requireNotNull(saved.photoPath)
            val photo = File(photoPath)
            Log.i("ShelfPulseIntegratedQA", "integrated_video_live_explicit_local_photo_saved")

            // Synthetic receiver is never contacted. Do not enqueue WorkManager
            // or enable autosync; actual prepared payload and Room CAS are used.
            check(prefs.saveSyncConfig(config).isSuccess)
            val binding = requireNotNull(prefs.readState().binding())
            assertTrue(repository.queueForSync(saved, binding))
            var sends = 0
            val connector = HttpSyncConnector()
            assertFalse(processPreparedBoundSync(
                loadState = prefs::readState, loadRows = repository::getPendingSyncSessions,
                prepare = connector::prepareSession,
                claim = { row, expected -> repository.claimQueuedSync(row.id, expected, row.syncRevision) },
                finish = { row, status, time ->
                    repository.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time)
                },
                send = { prepared, matching ->
                    sends++
                    check(matching.bearerToken == config.bearerToken)
                    val payload = JSONObject(String(prepared.bytes, Charsets.UTF_8))
                    assertEquals(savedId, payload.getJSONObject("session").getLong("id"))
                    val sending = requireNotNull(repository.getSessionById(savedId))
                    assertEquals("SENDING", sending.syncStatus)
                    assertEquals(binding.connectionId, sending.syncConnectionId)
                    Result.failure(IllegalStateException("Synthetic uncertain delivery"))
                }
            ))
            assertEquals(1, sends)
            val uncertain = requireNotNull(repository.getSessionById(savedId))
            assertEquals("UNCERTAIN", uncertain.syncStatus)
            assertEquals(binding.connectionId, uncertain.unresolvedSyncRecipients.single().connectionId)
            assertEquals(binding.recipientLabel, uncertain.unresolvedSyncRecipients.single().recipientLabel)
            assertTrue(repository.getPendingSyncSessions().isEmpty())

            // Exercise actual new capacity preflight on a valid archive,
            // through real Arabic History dialog. No SAF destination chosen.
            selectTab(R.string.tab_history)
            check(device.wait(Until.hasObject(text(R.string.history_title)), 15_000))
            click(R.string.backup_title)
            repeat(2) { index -> passwords()[index].text = phrase }
            click(R.string.backup_prepare_export)
            await("private verified encrypted archive", 60_000) { backup.state.value.phase == BackupPhase.EXPORT_READY }
            val counts = requireNotNull(backup.state.value.counts)
            assertEquals(1, counts.sessions)
            assertEquals(review.verifiedRecords.size, counts.records)
            assertEquals(1, counts.photos)
            val stageRoot = File(app.noBackupFilesDir, "inventory_export_staging")
            val stage = stageRoot.listFiles().orEmpty().single { it.isDirectory }
            val archive = File(stage, "inventory.spia")
            check(archive.isFile && archive.length() > 0)
            val digest = MessageDigest.getInstance("SHA-256")
            val sourceHash = photo.inputStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            var stagedPhotos = 0
            val key = phrase.toCharArray()
            val snapshot = try {
                archive.inputStream().use { input ->
                    PortableInventoryArchive.read(input, key, object : PortableInventoryArchive.PhotoStaging {
                        override fun stage(descriptor: PortablePhoto, bytes: ByteArray) {
                            stagedPhotos++
                            assertEquals(savedId, descriptor.sessionId)
                            assertEquals(photo.length(), descriptor.byteCount)
                            assertEquals(sourceHash, descriptor.sha256)
                            assertEquals(photo.length(), bytes.size.toLong())
                        }
                        override fun discard() = Unit
                    })
                }
            } finally { key.fill('\u0000') }
            assertEquals(1, stagedPhotos)
            val archived = snapshot.sessions.single()
            assertEquals(savedId, archived.id)
            assertTrue(archived.hasPhoto && archived.priorDeliveryPossible)
            assertEquals("UNCERTAIN", archived.freshRestoreInsert().syncStatus)
            assertNull(archived.freshRestoreInsert().syncConnectionId)
            val metadata = PortableInventoryMetadataCodec.encode(snapshot)
            try {
                val encoded = String(metadata, Charsets.UTF_8)
                check(!encoded.contains(config.bearerToken) && !encoded.contains(config.endpointUrl) &&
                    !encoded.contains(binding.connectionId) && !encoded.contains(photoPath))
            } finally { metadata.fill(0) }
            assertEquals(uncertain, repository.getSessionById(savedId))
            assertEquals(1L, portable.countRestoreSessions())
            click(R.string.backup_discard)
            await("private archive discarded") { backup.state.value.phase == BackupPhase.IDLE }
            check(stageRoot.listFiles().orEmpty().isEmpty())
            assertEquals(uncertain, repository.getSessionById(savedId))
            assertEquals(1, sends)
            assertTrue(photo.isFile)
            Log.i("ShelfPulseIntegratedQA", "integrated_uncertain_original_recipient_verified_backup_no_binding_export")
        } finally {
            videoForCleanup?.let { vm ->
                instrumentation.runOnMainSync { vm.cancelAudit() }
                withTimeout(20_000) { vm.awaitRetiredAudit() }
            }
            instrumentation.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callbacks)
                (latestResumed.get() ?: activity)?.finish()
            }
            prefs.clearSyncCredentials()
        }
        Unit
    }
}
