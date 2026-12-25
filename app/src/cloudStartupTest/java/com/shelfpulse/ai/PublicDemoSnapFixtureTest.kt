package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.regex.Pattern

/**
 * Actual system Photo Picker -> production MainActivity -> real NCNN result.
 * Public demo references only, not validation/training/held-out qualification.
 * The two exact crops are generated in CI scratch, not packaged in either APK.
 * Count misses are recorded, not suppressed or treated as a pipeline failure.
 */
@RunWith(AndroidJUnit4::class)
class PublicDemoSnapFixtureTest {
    private data class DemoCase(
        val id: String, val pngSha: String, val rgbSha: String,
        val width: Int, val height: Int, val reference: Int
    )

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

    private fun rgbSha(bitmap: Bitmap): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val row = IntArray(bitmap.width)
        val rgb = ByteArray(bitmap.width * 3)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) {
                val p = row[x]
                check(p ushr 24 == 255) { "Expected opaque RGB demo input" }
                rgb[x * 3] = (p ushr 16).toByte()
                rgb[x * 3 + 1] = (p ushr 8).toByte()
                rgb[x * 3 + 2] = p.toByte()
            }
            sha.update(rgb)
        }
        return hex(sha.digest())
    }

    @Test fun actualPickerReportsCompleteFrontageDemo(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT == 35)
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        check(info.longVersionCode == 14L && info.versionName == "2.5.0")
        val demo = when (InstrumentationRegistry.getArguments().getString("demoCase")) {
            "detergent-sparse" -> DemoCase("detergent-sparse", "e253fc7383ac812651c28be7ea746ce0a02e267b49368f7f61a2cf8f7d9e459f",
                "be2ee610e84dab2696de33d940dfc7badbf4715406fe9b49dd48a9800813f755", 580, 490, 2)
            "maple-frontages" -> DemoCase("maple-frontages", "59f06b8fceb9c345cd8c4aab03260b631a1958bfef4abf870b701f42c6122580",
                "936ea433660d3a9256ae1a9ea52c2bb068439e59a98b80a53b6159d61dd43842", 1780, 422, 8)
            else -> error("Only two explicitly approved public demos are accepted")
        }
        val file = File(app.cacheDir, "public-demo-${demo.id}.png")
        check(file.isFile && file.length() in 1L..(4L * 1024L * 1024L))
        val png = file.readBytes()
        check(hex(MessageDigest.getInstance("SHA-256").digest(png)) == demo.pngSha)
        val portable = app.database.portableInventoryDao()
        suspend fun inventoryEmpty(): Boolean =
            portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
                portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L
        check(inventoryEmpty())
        val sync = SyncPreferences(app).readState()
        check(sync.issue == null && !sync.config.enabled && !app.appUpdater.autoCheckEnabled.value)
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        suspend fun await(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
            try { withTimeout(timeoutMs) { while (!predicate()) delay(50) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("Public demo ${demo.id}: $label did not complete", e)
            }
        }
        await("offline") { offline() }
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        instrumentation.runOnMainSync { localeManager.applicationLocales = LocaleList.forLanguageTags("en") }
        check(localeManager.applicationLocales.get(0)?.language == "en")
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "shelfpulse-public-demo-${demo.id}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse demo QA")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        var host: MainActivity? = null
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(png) }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null) == 1)
            val stored = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
            check(stored.size == png.size && hex(MessageDigest.getInstance("SHA-256").digest(stored)) == demo.pngSha)

            val actual = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            )) as MainActivity
            host = actual
            val device = UiDevice.getInstance(instrumentation)
            fun actualForeground(): Boolean {
                var ready = false
                instrumentation.runOnMainSync {
                    ready = !actual.isDestroyed && actual.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        actual.resources.configuration.locales.get(0).language == "en"
                }
                return ready && device.currentPackageName == app.packageName && offline()
            }
            val engine = app.nativeEngine
            await("actual foreground and model startup", 60_000) {
                actualForeground() && engine.modelReady.value && engine.detectorEpoch() != null
            }
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(actual)[SnapVerifyViewModel::class.java] }
            check(vm.uiState.value.scanStatus == PhotoScanStatus.IDLE && vm.uiState.value.capturedBitmap == null)

            // Reuse the previously successful API35 system picker harness:
            // one actual media row, one visible thumbnail, no arbitrary selection.
            val import = By.desc(actual.getString(R.string.btn_import_photo)).pkg(app.packageName)
            val pickerButton = requireNotNull(device.wait(Until.findObject(import), 30_000)) {
                "Actual Snap Import Photo button missing"
            }
            check(pickerButton.isEnabled && !pickerButton.visibleBounds.isEmpty)
            pickerButton.click()
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000)) { "Actual Photo Picker thumbnail missing" }
            val images = device.findObjects(thumbnail)
            check(images.size == 1) { "Expected exactly one seeded public demo thumbnail" }
            val started = SystemClock.elapsedRealtime()
            images.single().click()
            await("actual picker return and real NCNN result", 90_000) {
                check(vm.uiState.value.scanStatus != PhotoScanStatus.FAILED) { "Actual NCNN result failed" }
                actualForeground() && vm.uiState.value.scanStatus == PhotoScanStatus.READY
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            val state = vm.uiState.value
            val bitmap = requireNotNull(state.capturedBitmap)
            check(bitmap.width == demo.width && bitmap.height == demo.height)
            check(rgbSha(bitmap) == demo.rgbSha) { "Actual imported Bitmap RGB differs from pinned crop" }
            check(state.scanMode == ScanMode.SINGLE_640 && state.depthMultiplier == 1)
            check(state.liveConfFilter == 0.32f && state.nmsThresh == 0.45f)
            check(!state.isSaved && state.lastSavedSessionId == null && vm.savingDrafts.value.isEmpty())
            check(state.detections.none { it.isManualMarker || it.isExcluded })
            check(state.detections.all { it.score.isFinite() && it.score in 0f..1f })
            val t = state.telemetry
            check(!t.isVulkanActive && t.targetResolution == 640 && t.tileCount == 1)
            check(t.totalLatencyMs.isFinite() && t.totalLatencyMs > 0 &&
                t.inferenceLatencyMs.isFinite() && t.preprocessMs.isFinite() && t.nmsMs.isFinite())
            check(t.rawBoxCount >= 0 && t.mergedBoxCount >= 0)
            val label = By.text(actual.getString(R.string.txt_products_detected)).pkg(app.packageName)
            val countLabel = requireNotNull(device.wait(Until.findObject(label), 30_000)) {
                "Actual completed result count label missing"
            }
            val observed = requireNotNull(countLabel.parent?.findObject(By.text(Pattern.compile("[0-9]+")))?.text?.toIntOrNull()) {
                "Actual displayed integer count missing next to localized result"
            }
            check(observed == state.visibleCount) { "UI count disagrees with actual imported ViewModel result" }
            check(observed == state.detections.count { it.score >= state.liveConfFilter })
            check(actualForeground() && inventoryEmpty() && !app.appUpdater.autoCheckEnabled.value)
            // Raw telemetry is an engine counter, not automatically a number of
            // sellable units. Signed error is only against the declared complete
            // foreground reference, including any model duplicates/misses.
            val scores = state.detections.map { it.score.toDouble() }
            val report = JSONObject().put("id", demo.id).put("locale", "en")
                .put("pngSha256", demo.pngSha).put("actualImportedRgbSha256", demo.rgbSha)
                .put("width", demo.width).put("height", demo.height)
                .put("referenceCompleteFrontageCount", demo.reference)
                .put("reportedRawBoxCount", t.rawBoxCount).put("reportedMergedBoxCount", t.mergedBoxCount)
                .put("nativeOutputCount", state.detections.size).put("visibleCount", observed)
                .put("belowDisplayThresholdCount", state.detections.size - observed)
                .put("nativeOutputMaxScore", scores.maxOrNull() ?: JSONObject.NULL)
                .put("nativeOutputMinScore", scores.minOrNull() ?: JSONObject.NULL)
                .put("signedVisibleErrorVsReference", observed - demo.reference)
                .put("nativeConfidenceThreshold", 0.25).put("displayConfidenceThreshold", state.liveConfFilter.toDouble())
                .put("nmsIoU", state.nmsThresh.toDouble()).put("targetResolution", t.targetResolution)
                .put("tileCount", t.tileCount).put("mode", state.scanMode.name).put("backend", "CPU")
                .put("inferenceLatencyMs", t.inferenceLatencyMs.toDouble())
                .put("preprocessMs", t.preprocessMs.toDouble()).put("nmsMs", t.nmsMs.toDouble())
                .put("engineTotalLatencyMs", t.totalLatencyMs.toDouble()).put("pickerToReadyMs", elapsed)
                .put("actualPicker", true).put("actualAppViewModel", true).put("actualUiCountVerified", true)
                .put("inventorySaved", false).put("api", Build.VERSION.SDK_INT).put("abi", Build.SUPPORTED_ABIS.first())
                .put("applicationId", app.packageName).put("versionCode", info.longVersionCode)
                .put("versionName", info.versionName).put("notQualificationBenchmark", true)
            Log.i("ShelfPulsePublicDemoQA", "SHELFPULSE_PUBLIC_DEMO_METRICS " + report.toString())
        } finally {
            instrumentation.runOnMainSync { host?.finish() }
            check(resolver.delete(uri, null, null) == 1) { "Only seeded demo MediaStore row cleanup failed" }
            check(file.delete()) { "Only staged demo cache file cleanup failed" }
        }
        Unit
    }
}
