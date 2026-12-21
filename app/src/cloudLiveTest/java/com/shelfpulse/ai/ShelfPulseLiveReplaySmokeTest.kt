package com.shelfpulse.ai

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPulseLiveReplaySmokeTest {
    @Test
    fun liveTabProcessesReplayAndCanPauseAndResume() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val device = UiDevice.getInstance(instrumentation)
        fun text(resource: Int) = By.text(app.getString(resource)).pkg(app.packageName)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        ))
        checkNotNull(device.wait(Until.findObject(text(R.string.tab_live_scan)), 30_000)).click()
        // Keep CameraX running over both phases of the six-second synthetic replay.
        check(device.wait(Until.hasObject(text(R.string.btn_save).enabled(true)), 45_000)) {
            "No valid Live Scan frame reached the UI"
        }
        SystemClock.sleep(8_000)
        val pause = checkNotNull(device.wait(Until.findObject(text(R.string.btn_pause)), 15_000)) {
            "Pause control absent after a valid replay frame"
        }
        // This is a single fixed button; its label and icon change while paused.
        val toggle = pause.visibleCenter
        pause.click()
        check(device.wait(Until.hasObject(text(R.string.btn_resume)), 15_000)) {
            "Resume control absent after tapping Pause"
        }
        // Drain any analysis already in flight, then mark a bounded quiet window.
        SystemClock.sleep(1_500)
        Log.i("ShelfPulseReplayQA", "SHELFPULSE_LIVE_UI phase=quiet_start")
        SystemClock.sleep(1_500)
        Log.i("ShelfPulseReplayQA", "SHELFPULSE_LIVE_UI phase=quiet_end")
        Log.i("ShelfPulseReplayQA", "SHELFPULSE_LIVE_UI phase=resume_tap")
        check(device.click(toggle.x, toggle.y)) { "Resume tap could not be dispatched" }
        SystemClock.sleep(6_000)
        check(device.currentPackageName == app.packageName) { "Live Scan app left the foreground" }
        Log.i("ShelfPulseReplayQA", "SHELFPULSE_LIVE_UI phase=finished saved=false")
    }
}
