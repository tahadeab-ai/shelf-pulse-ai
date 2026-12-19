package com.shelfpulse.ai

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.nativebridge.ModelAssetValidator
import com.shelfpulse.ai.ui.components.ImageImportHelper
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ShelfPulseDevelopmentPhotoTilingTest {
    @Test fun cans() = compare("dev-cans.png", expected = 6)
    @Test fun salt() = compare("dev-salt.png", expected = 13)
    @Test fun emptyCrop() = compare("dev-empty.png", expected = 0)
    @Test fun taggedEmptyCrop() = compare("dev-empty-price-tag.png", expected = 0)

    @Test fun fruitStack() = compare("dev-fruit-stack.png", expected = 2)
    @Test fun juicePair() = compare("dev-juice-pair.png", expected = 2)

    private fun compare(name: String, expected: Int) {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = test.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator") { "Isolated emulator only" }
        val application = app.applicationContext as ShelfPulseApplication
        val model = ModelAssetValidator.prepareModels(app)
        check(model.isReady) { "Verified model could not be prepared" }
        val engine = application.nativeEngine
        val source = File.createTempFile("shelf-dev-", ".png", app.cacheDir)
        val viewModel = SnapVerifyViewModel(engine, application.repository)
        var decoded: Bitmap? = null
        try {
            test.context.assets.open(name).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val bitmap = checkNotNull(ImageImportHelper.loadCappedBitmap(app, Uri.fromFile(source)))
            decoded = bitmap
            if (name == "dev-empty-price-tag.png") {
                assertEquals(1248, bitmap.width)
                assertEquals(552, bitmap.height)
            }
            check(engine.initialize(requireNotNull(model.paramPath), requireNotNull(model.binPath), false)) {
                "Pinned CPU initialization failed"
            }
            for ((mode, passes) in listOf(ScanMode.SINGLE_640 to 1, ScanMode.SAHI_2X2 to 5)) {
                val start = SystemClock.elapsedRealtime()
                test.runOnMainSync {
                    if (mode == ScanMode.SINGLE_640) viewModel.processImportedBitmap(bitmap)
                    else viewModel.setScanMode(mode)
                }
                val result = runBlocking {
                    withTimeout(90_000) {
                        viewModel.uiState.first {
                            it.scanMode == mode &&
                                (it.scanStatus == PhotoScanStatus.READY || it.scanStatus == PhotoScanStatus.FAILED)
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                val t = result.telemetry
                assertEquals("Inference did not complete for $name in $mode", PhotoScanStatus.READY, result.scanStatus)
                assertFalse(result.isSaved)
                assertFalse(t.isVulkanActive)
                assertEquals(passes, t.tileCount)
                assertEquals(0.32f, result.liveConfFilter, 0f)
                assertTrue(t.totalLatencyMs.isFinite() && t.totalLatencyMs > 0)
                val observed = result.visibleCount
                if (name in setOf("dev-fruit-stack.png", "dev-juice-pair.png", "dev-empty-price-tag.png")) {
                    val entries = result.detections
                    val cutoff = result.liveConfFilter
                    val manual = entries.count { it.isManualMarker }
                    val excluded = entries.count { it.isExcluded }
                    val nonFinite = entries.count { !it.score.isFinite() }
                    val below = entries.count { !it.isManualMarker && it.score < cutoff }
                    val above = entries.count { !it.isManualMarker && it.score >= cutoff }
                    val visibleExcluded = result.visibleDetections.count { it.isExcluded }
                    assertEquals(0, manual)
                    assertEquals(0, nonFinite)
                    assertEquals(entries.size, below + above)
                    assertEquals(above - visibleExcluded, observed)
                    Log.i("ShelfPulseDevQA", "SHELFPULSE_DEV_DISPLAY fixture=$name mode=$mode " +
                        "returned=${entries.size} cutoff=$cutoff below=$below above=$above " +
                        "excluded=$excluded visible_excluded=$visibleExcluded manual=$manual visible=$observed " +
                        "min_score=${entries.minOfOrNull { it.score } ?: "-"} " +
                        "max_score=${entries.maxOfOrNull { it.score } ?: "-"}")
                }
                if (name == "dev-salt.png") {
                    assertEquals(1277, bitmap.width)
                    assertEquals(280, bitmap.height)
                    val visible = result.visibleDetections.filterNot { it.isExcluded }
                    assertEquals(observed, visible.size)
                    assertTrue(visible.none { it.isManualMarker })
                    val boxes = visible.joinToString(";") {
                        "${it.x1},${it.y1},${it.x2},${it.y2}"
                    }.ifEmpty { "-" }
                    check(boxes.length <= 3500) { "Geometry exceeds test transport budget" }
                    Log.i("ShelfPulseDevQA", "SHELFPULSE_DEV_GEOM mode=$mode count=$observed boxes=$boxes")
                }
                val size = "${bitmap.width}x${bitmap.height}"
                Log.i("ShelfPulseDevQA", "SHELFPULSE_DEV_TILE fixture=$name size=$size mode=$mode " +
                    "backend=CPU expected=$expected observed=$observed error=${observed - expected} " +
                    "passes=${t.tileCount} raw=${t.rawBoxCount} merged=${t.mergedBoxCount} " +
                    "native_ms=${t.totalLatencyMs} elapsed_ms=$elapsed")
            }
        } finally {
            // A timed-out JNI call may still hold the bitmap. Do not recycle a live input.
            if (!viewModel.uiState.value.isProcessing) {
                decoded?.recycle()
                engine.release()
            }
            source.delete()
        }
    }
}
