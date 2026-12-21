package com.shelfpulse.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyUiState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class ShelfPulseBottleSmokeTest {
    private fun ByteArray.sha256(): String =
        MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

    @Test
    fun nativeCpuRunsIdenticalLockedRgbInputs() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val fixtureDir = File(app.filesDir, "bottle-fixtures")
        val lockBytes = File(fixtureDir, "bottle-smoke-hf-lock-v1.json").readBytes()
        val lockSha = "5adc62574179a139955e4e0c27556c460c4a5e4fe05a8e67e5795c3c81df1bdc"
        check(lockBytes.sha256() == lockSha)
        val fixtures = JSONObject(lockBytes.toString(Charsets.UTF_8)).getJSONArray("cases")
        val resultPath = File(app.filesDir, "bottle-ncnn.json")
        check(!resultPath.exists() || resultPath.delete()) { "Cannot remove stale test result" }
        val modelDir = File(app.cacheDir, "bottle-smoke-model").also { check(it.exists() || it.mkdir()) }
        val assets = listOf(
            "model.ncnn.param" to "de23d8459a0e0b280b33a2ff4e68758f8daa3563960f355cdf6a362908ab53d1",
            "model.ncnn.bin" to "18e0f8d1fc7e4835796ad6c0c38da990adf109c6bd5f7b9f75a41012da9ad394",
        )
        for ((name, digest) in assets) {
            val bytes = app.assets.open("models/$name").use { it.readBytes() }
            check(bytes.sha256() == digest) { "Packaged default model asset changed: $name" }
            File(modelDir, name).writeBytes(bytes)
        }
        val engine = ShelfPulseNativeEngine()
        check(engine.initialize(File(modelDir, assets[0].first).path, File(modelDir, assets[1].first).path, false))
        val cases = JSONArray()
        try {
            val defaults = SnapVerifyUiState()
            for (i in 0 until fixtures.length()) {
                val row = fixtures.getJSONObject(i)
                val imageName = row.getString("file")
                check(imageName.matches(Regex("[a-z0-9-]+\\.(png|webp)")))
                val fixtureBytes = File(fixtureDir, imageName).readBytes()
                check(fixtureBytes.sha256() == row.getString("file_sha")) { "Locked encoded image changed" }
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(
                    fixtureBytes, 0, fixtureBytes.size,
                    BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
                ))
                try {
                    val width = bitmap.width
                    val height = bitmap.height
                    val dimensions = row.getJSONArray("dimensions")
                    check(width == dimensions.getInt(0) && height == dimensions.getInt(1))
                    val pixels = IntArray(width * height)
                    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                    val rgb = ByteArray(pixels.size * 3)
                    pixels.forEachIndexed { j, rgba ->
                        check(rgba ushr 24 == 0xff)
                        rgb[j * 3] = (rgba ushr 16).toByte()
                        rgb[j * 3 + 1] = (rgba ushr 8).toByte()
                        rgb[j * 3 + 2] = rgba.toByte()
                    }
                    val digest = rgb.sha256()
                    check(digest == row.getString("rgb_sha")) { "Android decoded different RGB pixels" }
                    val (detections, telemetry) = checkNotNull(engine.detectBitmapOrNull(
                        bitmap, confThresh = 0.25f, nmsThresh = defaults.nmsThresh,
                        enableTracking = false, targetSize = 640,
                    )) { "Incomplete native inference" }
                    check(!telemetry.isVulkanActive) { "Expected NCNN CPU" }
                    val all = JSONArray()
                    val shown = JSONArray()
                    for (det in detections) {
                        val box = JSONArray(listOf(det.x1.toDouble() * width, det.y1.toDouble() * height,
                            det.x2.toDouble() * width, det.y2.toDouble() * height))
                        val item = JSONObject().put("xyxy", box).put("score", det.score.toDouble())
                            .put("class_id", det.classId)
                        all.put(item)
                        if (!det.isExcluded && (det.isManualMarker || det.score >= defaults.liveConfFilter)) {
                            shown.put(item)
                        }
                    }
                    cases.put(JSONObject().put("id", row.getString("id")).put("rgb_sha", digest)
                        .put("width", width).put("height", height)
                        .put("native_ms", telemetry.totalLatencyMs.toDouble())
                        .put("detections", all).put("displayed_detections", shown))
                } finally {
                    bitmap.recycle()
                }
            }
            check(cases.length() == 5)
            resultPath.writeText(JSONObject().put("engine", "ShelfPulse packaged NCNN")
                .put("backend", "CPU").put("lock_sha256", lockSha).put("cases", cases).toString(2))
        } finally {
            engine.release()
        }
    }
}
