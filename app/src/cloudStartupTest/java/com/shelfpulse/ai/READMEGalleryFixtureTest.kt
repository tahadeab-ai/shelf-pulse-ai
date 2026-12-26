package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeMode
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import com.shelfpulse.ai.update.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Real, unmodified MainActivity gallery on a disposable offline x86 emulator.
 * Input uses the previously reviewed app-owned synthetic clip and its first
 * decoded frame, passed through the real production ViewModel input seams.
 * No replacement composables, mock detections, real external sync or install.
 * Explicit Dark/Light selection is real; only migrated surfaces adapt.
 * Legacy OTA modal stays dark; representative Live retired review adapts, not active camera HUD.
 */
@RunWith(AndroidJUnit4::class)
class READMEGalleryFixtureTest {
    @Test fun captureActualBilingualAppearanceGallery(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        check(info.longVersionCode == 14L && info.versionName == "2.5.0")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val appearance = requireNotNull(InstrumentationRegistry.getArguments().getString("appearance"))
        check(appearance in setOf("dark", "light"))
        val desired = if (appearance == "light") ShelfPulseThemeMode.LIGHT else ShelfPulseThemeMode.DARK
        val includeLive = (language == "en" && appearance == "dark") || (language == "ar" && appearance == "light")
        val storage = ShelfPulseThemeStorage(app)
        check(storage.read() == ShelfPulseThemeMode.DARK)
        val device = UiDevice.getInstance(instrumentation)
        check(device.displayWidth == 400 && device.displayHeight == 800)
        val locales = LocaleList.forLanguageTags(language)
        val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocales(locales)
        })
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        suspend fun await(phase: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
            try { withTimeout(timeoutMs) { while (!predicate()) delay(50) } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("Gallery precondition failed: $phase ($language)", failure)
            }
        }
        await("offline") { offline() }
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val portable = app.database.portableInventoryDao()
        check(portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
            portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L)
        val sync = SyncPreferences(app).readState()
        check(sync.issue == null && !sync.config.enabled)
        check(!app.appUpdater.autoCheckEnabled.value)
        val clip = File(app.cacheDir, "synthetic-short.mp4")
        val clipSha = "5e1001e10e4d9307f8c85caea94f8e861eeccbbcc2be542560d37fdb4a45a649"
        check(clip.isFile && clip.length() == 1958L)
        val sourceHash = MessageDigest.getInstance("SHA-256").digest(clip.readBytes())
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        check(sourceHash == clipSha)
        val out = File(app.cacheDir, "readme-gallery")
        check(out.mkdir())
        val captures = JSONArray()
        val engine = app.nativeEngine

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
        var videoForCleanup: VideoAuditViewModel? = null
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
        suspend fun capture(route: String, nav: Int?, required: List<Int>, proof: JSONObject,
            validState: () -> Boolean = { true }) {
            await("actual $route screen and foreground") {
                hostReady() && selectedThemeReady() && engine.modelReady.value && engine.detectorEpoch() != null &&
                    (nav == null || navSelected(nav)) && required.all(::visible) && validState()
            }
            instrumentation.waitForIdleSync()
            check(hostReady() && selectedThemeReady() && (nav == null || navSelected(nav)) && required.all(::visible) && validState())
            val png = File(out, "${language}-$appearance-$route.png")
            check(!png.exists())
            val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                check(image.width == 400 && image.height == 800)
                FileOutputStream(png).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                check(png.length() in 1L..(4L * 1024L * 1024L))
            } finally { image.recycle() }
            check(hostReady() && selectedThemeReady() && (nav == null || navSelected(nav)) && required.all(::visible) && validState())
            captures.put(JSONObject()
                .put("filename", png.name).put("route", route).put("locale", language)
                .put("layout", if (language == "ar") "RTL" else "LTR")
                .put("selectedAppTheme", appearance).put("systemNight", true)
                .put("appearancePersisted", true).put("systemBarContrastVerified", true)
                .put("surfaceScope", if (route == "ota") "legacy-fixed-dark-modal" else if (route == "video") "compact-dedicated-controls-adapt; viewport-fixed-dark" else if (route == "snap") "result-controls-adapt; viewport-fixed-dark" else if (route == "live-retired") "retired-review-adapts; active-camera-HUD-fixed-dark" else "history-list-adapts")
                .put("foreground", true).put("actualSelectedNavigation", nav != null)
                .put("modelReady", engine.modelReady.value).put("proof", proof))
            Log.i("ShelfPulseGalleryQA", "gallery=$language appearance=$appearance route=$route actual_capture_verified")
        }
        try {
            await("resumed localized Activity") { hostReady() }
            selectTab(R.string.tab_history)
            click(R.string.appearance_title)
            check(device.wait(Until.hasObject(By.textContains(label(R.string.appearance_partial_scope))), 10_000))
            if (desired == ShelfPulseThemeMode.LIGHT) click(R.string.appearance_light)
            await("actual persisted appearance and matching shell bars") { selectedThemeReady() }
            click(R.string.btn_close)
            await("actual appearance dialog dismissed") { !visible(R.string.appearance_system) }
            check(selectedThemeReady())
            await("native detector startup", 60_000) { engine.modelReady.value && engine.detectorEpoch() != null }
            lateinit var snap: SnapVerifyViewModel
            lateinit var video: VideoAuditViewModel
            lateinit var live: LiveScanViewModel
            instrumentation.runOnMainSync {
                val owners = ViewModelProvider(host)
                snap = owners[SnapVerifyViewModel::class.java]
                video = owners[VideoAuditViewModel::class.java]
                live = owners[LiveScanViewModel::class.java]
                videoForCleanup = video
            }
            selectTab(R.string.tab_snap_verify)
            await("actual Snap import and capture controls") {
                visible(R.string.btn_import_photo) && visible(R.string.btn_capture)
            }
            // Actual frame decode, actual production NCNN ingress. This does
            // not exercise the Android photo picker; caption identifies seam.
            val retriever = MediaMetadataRetriever()
            val frame = try {
                retriever.setDataSource(clip.absolutePath)
                val decoded = requireNotNull(retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC))
                try { requireNotNull(decoded.copy(Bitmap.Config.ARGB_8888, false)) }
                finally { decoded.recycle() }
            } finally { retriever.release() }
            val detector = requireNotNull(engine.detectorEpoch())
            instrumentation.runOnMainSync { check(snap.processImportedBitmap(frame, detector)) }
            await("actual Snap result", 60_000) {
                check(snap.uiState.value.scanStatus != PhotoScanStatus.FAILED)
                snap.uiState.value.scanStatus == PhotoScanStatus.READY
            }
            val photo = snap.uiState.value
            check(photo.capturedBitmap != null && portable.countRestoreSessions() == 0L)
            capture("snap", R.string.tab_snap_verify, listOf(R.string.btn_retake),
                JSONObject().put("input", "first decoded synthetic clip frame via real ViewModel")
                    .put("photoStatus", photo.scanStatus.name).put("nativeDetections", photo.detections.size)
                    .put("visibleCount", photo.visibleCount).put("notAccuracyBenchmark", true)) {
                snap.uiState.value.scanStatus == PhotoScanStatus.READY
            }

            if (includeLive) {
                selectTab(R.string.tab_live_scan)
                await("actual Live owner admitted", 45_000) {
                    live.hasClaimedOwner.value && live.ownsTracker.value && live.captureModelEpoch() != null
                }
                click(R.string.btn_pause)
                await("actual Live paused") { live.uiState.value.isPaused }
            }
            selectTab(R.string.tab_video_audit)
            check(device.wait(Until.hasObject(By.text(label(R.string.btn_import_video)).pkg(app.packageName)), 15_000))
            instrumentation.runOnMainSync { video.setVideoUri(app, Uri.fromFile(clip)) }
            await("actual synthetic MP4 metadata") { video.uiState.value.canStart }
            click(R.string.btn_start_audit)
            await("actual complete synthetic video", 60_000) { !video.uiState.value.isAuditing && video.uiState.value.canSave }
            withTimeout(15_000) { video.awaitRetiredAudit() }
            val review = video.uiState.value
            check(review.auditStatus == VideoAuditStatus.COMPLETE && review.totalFrames > 0 &&
                review.currentFrame == review.totalFrames && review.currentPreviewBitmap != null)
            check(engine.activeVideoTrackerEpoch.value == null && portable.countRestoreSessions() == 0L)
            capture("video", R.string.tab_video_audit, listOf(R.string.btn_save_session),
                JSONObject().put("input", "synthetic clip via real ViewModel")
                    .put("videoStatus", review.auditStatus.name).put("processedFrames", review.currentFrame)
                    .put("totalFrames", review.totalFrames).put("visibleTrackedCount", review.uniqueTrackedCount)) {
                video.uiState.value == review
            }

            if (includeLive) {
                await("completed Video retired actual paused Live owner") {
                    live.hasClaimedOwner.value && !live.ownsTracker.value && live.captureModelEpoch() == null
                }
                val frozen = live.uiState.value
                selectTab(R.string.tab_live_scan)
                val status = if (frozen.isDetachedReview) R.string.live_model_retired else R.string.live_owner_retired
                fun retired(): Boolean {
                    val current = live.uiState.value
                    return live.hasClaimedOwner.value && !live.ownsTracker.value && live.captureModelEpoch() == null &&
                        current.frontFacings == frozen.frontFacings &&
                        current.totalCountWithDepth == frozen.totalCountWithDepth && current.isPaused == frozen.isPaused &&
                        current.isDetachedReview == frozen.isDetachedReview && current.isSaved == frozen.isSaved &&
                        current.linkedBarcode == frozen.linkedBarcode &&
                        !visible(R.string.btn_pause) && !visible(R.string.btn_resume)
                }
                await("actual retired review status and reset action") {
                    retired() && visible(status) && visible(R.string.btn_reset_counter)
                }
                // Same rendered status swatch as the successful actual Live appearance fixture.
                val rgb = if (appearance == "light") 0xF8FAFC else 0x0F172A
                await("actual retired Live status swatch") {
                    val bounds = nodes(status).firstOrNull { !it.visibleBounds.isEmpty }?.visibleBounds
                        ?: return@await false
                    val image = instrumentation.uiAutomation.takeScreenshot() ?: return@await false
                    try {
                        var n = 0
                        for (y in (bounds.top - 12).coerceAtLeast(0) until (bounds.bottom + 12).coerceAtMost(image.height) step 2)
                            for (x in (bounds.left - 12).coerceAtLeast(0) until (bounds.right + 12).coerceAtMost(image.width) step 2) {
                                val pixel = image.getPixel(x, y)
                                if (listOf(0, 8, 16).all { shift ->
                                    kotlin.math.abs(((pixel shr shift) and 255) - ((rgb shr shift) and 255)) <= 3
                                }) n++
                            }
                        n >= 30
                    } finally { image.recycle() }
                }
                capture("live-retired", R.string.tab_live_scan, listOf(status, R.string.btn_reset_counter),
                    JSONObject().put("retiredOwner", true).put("activeTracker", false)
                        .put("statusSwatchVerified", true).put("notActiveCamera", true)
                        .put("notAccuracyBenchmark", true)) { retired() }
                selectTab(R.string.tab_video_audit)
                check(review == video.uiState.value)
            }
            // Exact previously proven explicit UI save of the real Video result.
            click(R.string.btn_save_session)
            val dialog = By.text(label(R.string.dialog_session_title)).pkg(app.packageName)
            check(device.wait(Until.hasObject(dialog), 15_000))
            click(R.string.btn_save)
            check(device.wait(Until.gone(dialog), 15_000))
            await("explicit completed draft saved") {
                val state = video.uiState.value
                check(!state.saveFailed)
                state.generation == review.generation + 1 && state.auditStatus == VideoAuditStatus.IDLE &&
                    state.videoUri == null && !state.canCommitReview && video.savingDrafts.value.isEmpty()
            }
            val rows = withTimeout(5_000) { app.repository.allSessions.first() }
            check(rows.size == 1 && portable.countRestoreSessions() == 1L)
            check(rows.single().mode == "VIDEO_AUDIT" && rows.single().syncStatus == "LOCAL_ONLY" &&
                rows.single().totalCount == review.totalCountWithDepth)
            selectTab(R.string.tab_history)
            await("actual history route") { visible(R.string.history_title) }
            repeat(8) { if (!visible(R.string.sync_status_local)) swipe(true) }
            capture("history", R.string.tab_history, listOf(R.string.sync_status_local),
                JSONObject().put("inventorySessions", portable.countRestoreSessions())
                    .put("savedMode", "VIDEO_AUDIT").put("delivery", "LOCAL_ONLY")
                    .put("explicitSave", true).put("syntheticDemo", true))

            check(navSelected(R.string.tab_history))
            click(R.string.ota_title)
            check(!app.appUpdater.autoCheckEnabled.value && app.appUpdater.state.value.phase == AppUpdater.Phase.IDLE)
            // Modal hides nav semantics; exact title+description+idle label and
            // prior confirmed History route identify the actual updater dialog.
            capture("ota", null, listOf(R.string.ota_title, R.string.ota_description, R.string.ota_idle),
                JSONObject().put("historyBeforeDialog", true).put("updaterPhase", "IDLE")
                    .put("autoCheck", false).put("noDownloadOrInstall", true)) {
                !app.appUpdater.autoCheckEnabled.value && app.appUpdater.state.value.phase == AppUpdater.Phase.IDLE
            }
            check(portable.countRestoreSessions() == 1L && portable.countRestoreUncertainties() == 0L)
            check(captures.length() == (if (includeLive) 5 else 4))
            File(out, "${language}-$appearance-evidence.json").writeText(JSONObject()
                .put("schemaVersion", 1).put("locale", language).put("selectedAppTheme", appearance).put("applicationId", app.packageName)
                .put("versionCode", info.longVersionCode).put("versionName", info.versionName)
                .put("api", Build.VERSION.SDK_INT).put("abi", Build.SUPPORTED_ABIS.first())
                .put("width", 400).put("height", 800).put("modelInputSha256", clipSha)
                .put("screens", captures).toString())
            Log.i("ShelfPulseGalleryQA", "gallery=$language appearance=$appearance all_actual_screens_verified")
        } finally {
            instrumentation.runOnMainSync {
                videoForCleanup?.cancelAudit()
                host.finish()
            }
        }
        Unit
    }
}
