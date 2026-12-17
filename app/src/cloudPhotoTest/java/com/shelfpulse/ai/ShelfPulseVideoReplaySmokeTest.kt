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
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class ShelfPulseVideoReplaySmokeTest {
    @Test
    fun completesSyntheticReplayThroughSystemVideoPicker() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val device = UiDevice.getInstance(instrumentation)
        val resolver = app.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "shelfpulse-replay.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ShelfPulse QA")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }))
        try {
            instrumentation.context.assets.open("shelfpulse-replay.mp4").use { input ->
                checkNotNull(resolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null) == 1)
            app.startActivity(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            ))
            fun text(resource: Int) = By.text(app.getString(resource)).pkg(app.packageName)
            checkNotNull(device.wait(Until.findObject(text(R.string.tab_video_audit)), 30_000)).click()
            checkNotNull(device.wait(Until.findObject(text(R.string.btn_import_video)), 30_000)).click()
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000)) { "Video Picker did not show the fixture" }
            val videos = device.findObjects(thumbnail)
            assertEquals("The clean emulator must expose exactly one video", 1, videos.size)
            videos.single().click()
            val initial = By.text(app.getString(R.string.video_audit_sample_progress, 0, 24)).pkg(app.packageName)
            check(device.wait(Until.hasObject(initial), 30_000)) { "Expected 24 samples for the six-second fixture" }
            check(!device.hasObject(text(R.string.btn_save_session))) { "Save became available before audit" }
            checkNotNull(device.wait(Until.findObject(text(R.string.btn_start_audit)), 30_000)).click()
            check(device.wait(Until.hasObject(text(R.string.btn_save_session)), 90_000)) {
                "Video audit did not complete all scheduled samples"
            }
            val complete = By.text(app.getString(R.string.video_audit_sample_progress, 24, 24)).pkg(app.packageName)
            check(device.hasObject(complete)) { "Expected 24 processed samples" }
            Log.i("ShelfPulseReplayQA", "SHELFPULSE_VIDEO_REPLAY processed=24 scheduled=24 saved=false")
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
