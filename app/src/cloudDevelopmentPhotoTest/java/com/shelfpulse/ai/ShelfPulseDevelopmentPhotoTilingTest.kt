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
import org.json.JSONObject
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

    @Test fun smallCartons() = compare("dev-small-cartons.png", expected = null)

    private data class Region(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        init {
            require(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom)
        }

        private val area get() = (right - left) * (bottom - top)

        fun iou(other: Region): Double {
            val overlap = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0.0) *
                (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0.0)
            return overlap / (area + other.area - overlap)
        }
    }

    // Each mask represents target assignments reachable with distinct detections.
    private fun matchedTargets(maskByDetection: List<Int>): Int {
        var reachable = setOf(0)
        for (mask in maskByDetection) {
            reachable = reachable + reachable.flatMap { used ->
                listOf(1, 2).filter { (mask and it) != 0 && (used and it) == 0 }.map { used or it }
            }
        }
        return reachable.maxOf { Integer.bitCount(it) }
    }

    @Test fun oneToOneTargetAssignments() {
        assertEquals(0, matchedTargets(emptyList()))
        assertEquals(1, matchedTargets(listOf(3)))
        assertEquals(1, matchedTargets(listOf(1, 1)))
        assertEquals(2, matchedTargets(listOf(3, 1)))
        assertEquals(2, matchedTargets(listOf(2, 1)))
    }

    private fun compare(name: String, expected: Int?) {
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
                if (expected == null) {
                    val reference = test.context.assets.open("development_small_cartons_reference.json")
                        .bufferedReader().use { JSONObject(it.readText()) }
                    val size = reference.getJSONArray("oriented_size")
                    val width = size.getDouble(0)
                    val height = size.getDouble(1)
                    check(kotlin.math.abs(bitmap.width.toDouble() / bitmap.height - width / height) < 0.005)
                    val boxes = reference.getJSONArray("target_boxes_xyxy")
                    check(boxes.length() == 2)
                    val truth = (0 until boxes.length()).map { index ->
                        val b = boxes.getJSONArray(index)
                        Region(b.getDouble(0) / width, b.getDouble(1) / height,
                            b.getDouble(2) / width, b.getDouble(3) / height)
                    }
                    val visible = result.visibleDetections.filterNot { it.isExcluded || it.isManualMarker }
                    assertEquals(observed, visible.size)
                    val ious = visible.map { det ->
                        val region = Region(det.x1.toDouble(), det.y1.toDouble(),
                            det.x2.toDouble(), det.y2.toDouble())
                        truth.map { it.iou(region) }
                    }
                    val masks = ious.map { scores ->
                        scores.withIndex().fold(0) { mask, (index, iou) ->
                            if (iou >= 0.5) mask or (1 shl index) else mask
                        }
                    }
                    val best = truth.indices.joinToString(",") { index ->
                        (ious.maxOfOrNull { it[index] } ?: 0.0).toString()
                    }
                    Log.i("ShelfPulseDevQA", "SHELFPULSE_DEV_CARTONS mode=$mode backend=CPU " +
                        "targets=2 matched=${matchedTargets(masks)} scene_visible=$observed " +
                        "passes=${t.tileCount} best_ious=$best elapsed_ms=$elapsed")
                    continue
                }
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
                    if (name == "dev-empty-price-tag.png") {
                        val reference = test.context.assets.open("dev-empty-price-tag-reference.json")
                            .bufferedReader().use { JSONObject(it.readText()) }
                        val rect = reference.getJSONArray("tag_roi_in_crop_xyxy")
                        val left = rect.getDouble(0) / bitmap.width
                        val top = rect.getDouble(1) / bitmap.height
                        val right = rect.getDouble(2) / bitmap.width
                        val bottom = rect.getDouble(3) / bitmap.height
                        check(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom)
                        val tagArea = (right - left) * (bottom - top)
                        val visible = result.visibleDetections.filterNot { it.isExcluded }
                        assertEquals(observed, visible.size)
                        var center = 0
                        var mostly = 0
                        var matched = 0
                        var maxIou = 0.0
                        for (box in visible) {
                            val x1 = box.x1.toDouble()
                            val x2 = box.x2.toDouble()
                            val y1 = box.y1.toDouble()
                            val y2 = box.y2.toDouble()
                            check(x1 >= 0 && y1 >= 0 && x2 <= 1 && y2 <= 1 && x1 < x2 && y1 < y2)
                            val area = (x2 - x1) * (y2 - y1)
                            val overlap = (minOf(x2, right) - maxOf(x1, left)).coerceAtLeast(0.0) *
                                (minOf(y2, bottom) - maxOf(y1, top)).coerceAtLeast(0.0)
                            val iou = overlap / (tagArea + area - overlap)
                            val cx = (x1 + x2) / 2
                            val cy = (y1 + y2) / 2
                            if (cx >= left && cx < right && cy >= top && cy < bottom) ++center
                            if (overlap / area >= 0.8) ++mostly
                            if (iou >= 0.5) ++matched
                            maxIou = maxOf(maxIou, iou)
                        }
                        Log.i("ShelfPulseDevQA", "SHELFPULSE_DEV_TAG mode=$mode visible=${visible.size} " +
                            "center_inside=$center mostly_inside=$mostly iou_ge_half=$matched max_iou=$maxIou")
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
