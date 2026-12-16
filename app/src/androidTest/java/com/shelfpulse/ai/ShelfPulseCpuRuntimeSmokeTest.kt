package com.shelfpulse.ai

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.nativebridge.ModelAssetValidator
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPulseCpuRuntimeSmokeTest {
    @Test
    fun pinnedModelRunsTiledPhotoInferenceOnCpu() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = ModelAssetValidator.prepareModels(context)
        assertTrue("Pinned model assets did not load: ${model.errorMessage}", model.isReady)
        val engine = ShelfPulseNativeEngine()
        val blankPhoto = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }

        try {
            assertTrue("NCNN did not initialize the pinned model on CPU", engine.initialize(
                paramPath = requireNotNull(model.paramPath),
                binPath = requireNotNull(model.binPath),
                useGpu = false
            ))
            val (detections, telemetry) = checkNotNull(
                engine.detectBitmapTiled(blankPhoto, confThresh = 0.25f, gridSize = 2)
            ) { "Tiled photo inference was incomplete or failed, not a verified zero count" }
            assertFalse("CPU-only fixture unexpectedly used Vulkan", telemetry.isVulkanActive)
            assertTrue("Expected positive measured inference time", telemetry.inferenceLatencyMs.isFinite() &&
                telemetry.inferenceLatencyMs > 0f)
            assertEquals("Unexpected detections on a synthetic blank photo", 0, detections.size)
        } finally {
            blankPhoto.recycle()
            engine.release()
        }
    }
}
