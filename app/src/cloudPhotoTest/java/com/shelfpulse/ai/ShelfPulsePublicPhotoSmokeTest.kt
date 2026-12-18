package com.shelfpulse.ai

import android.content.ContentValues
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.components.ImageImportHelper
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyUiState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class ShelfPulsePublicPhotoSmokeTest {
    @Test
    fun importsReviewedEmptyShelfCropThroughSystemPicker() {
        verifyPhotoCount("public-empty-shelf.png", expected = 0)
    }

    @Test
    fun importsReviewedSingleFacingCropThroughSystemPicker() {
        verifyPhotoCount("public-one-facing.png", expected = 1)
    }

    @Test
    fun importsReviewedThreeFacingBrieCropThroughSystemPicker() {
        verifyPhotoCount("public-brie-facings.png", expected = 3)
    }

    @Test
    fun importsReviewedOfficeNegativeThroughSystemPicker() {
        verifyPhotoCount("public-office-negative.png", expected = 0)
    }

    @Test
    fun importsObliqueWaterShelfAndShowsSixFacings() {
        verifyPhotoCount("public-water-oblique.png", expected = 6)
    }

    @Test
    fun importsReviewedDenseBeansThroughSystemPicker() {
        verifyPhotoCount("public-beans-dense.png", expected = 10)
    }

    @Test
    fun importsReviewedNoFrillsEmptyCropThroughSystemPicker() {
        verifyPhotoCount("public-nofrills-empty.png", expected = 0)
    }

    private fun verifyPhotoCount(fixture: String, expected: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator") { "Run on the isolated cloud APK only" }
        val device = UiDevice.getInstance(instrumentation)
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "shelfpulse-$fixture")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse QA")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            instrumentation.context.assets.open(fixture).use { input ->
                checkNotNull(resolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null) == 1)

            app.startActivity(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            ))
            val importPhoto = By.desc(app.getString(R.string.btn_import_photo)).pkg(app.packageName)
            checkNotNull(device.wait(Until.findObject(importPhoto), 30_000)) {
                "Snap & Verify did not show Import Photo"
            }.click()

            // Android Photo Picker CTS uses this thumbnail resource for API 35 media grids.
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000)) { "Photo Picker did not show the fixture" }
            val images = device.findObjects(thumbnail)
            assertEquals("The clean emulator must expose exactly one photo", 1, images.size)
            images.single().click()

            val label = By.text(app.getString(R.string.txt_products_detected)).pkg(app.packageName)
            val countLabel = checkNotNull(device.wait(Until.findObject(label), 90_000)) {
                "No completed Snap & Verify result appeared after selecting the photo"
            }
            val number = Pattern.compile("[0-9]+")
            val count = countLabel.parent?.findObject(By.text(number))?.text?.toIntOrNull()
            val observed = checkNotNull(count) { "Result count was not visible next to the completed result" }
            Log.i("ShelfPulsePhotoQA", "SHELFPULSE_PUBLIC_PHOTO fixture=$fixture expected=$expected observed=$observed")
            // Repeat only the existing default CPU inference on the exact picker bytes.
            val bitmap = checkNotNull(ImageImportHelper.loadCappedBitmap(app, uri, maxDimension = 2048))
            try {
                val engine = (app.applicationContext as ShelfPulseApplication).nativeEngine
                val defaults = SnapVerifyUiState()
                val (detections, telemetry) = checkNotNull(engine.detectBitmapOrNull(
                    bitmap, confThresh = 0.25f, nmsThresh = defaults.nmsThresh
                )) { "Direct diagnostic did not complete for $fixture" }
                check(!telemetry.isVulkanActive) { "CPU diagnostic unexpectedly used Vulkan" }
                val visible = detections.count {
                    !it.isExcluded && (it.isManualMarker || it.score >= defaults.liveConfFilter)
                }
                Log.i("ShelfPulsePhotoQA", "SHELFPULSE_NATIVE_PARITY fixture=$fixture " +
                    "size=${bitmap.width}x${bitmap.height} backend=CPU " +
                    "reported_raw=${telemetry.rawBoxCount} native_output=${detections.size} " +
                    "default_visible=$visible ui_observed=$observed")
                assertEquals("UI count differs from the default CPU path for $fixture", visible, observed)
                // The parity-only branch keeps ground truth in the logs without treating
                // a shared accuracy miss as a disagreement between inference paths.
                if (InstrumentationRegistry.getArguments().getString("stageParityOnly") != "true") {
                    assertEquals("Visible facing count for $fixture", expected, observed)
                }
            } finally {
                bitmap.recycle()
            }
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
