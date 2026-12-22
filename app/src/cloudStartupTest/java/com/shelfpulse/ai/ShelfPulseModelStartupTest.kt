package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPulseModelStartupTest {
    @Test
    fun nativeLoadFailureBlocksAuditUntilRealRetrySucceeds() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT >= 33)
        val language = InstrumentationRegistry.getArguments().getString("startupLocale")
        check(language == "en" || language == "ar")
        val locales = LocaleList.forLanguageTags(language!!)
        checkNotNull(app.getSystemService(LocaleManager::class.java)).applicationLocales = locales
        val localized = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocales(locales) }
        )
        val device = UiDevice.getInstance(instrumentation)
        fun text(resource: Int) = By.text(localized.getString(resource)).pkg(app.packageName)
        fun desc(resource: Int) = By.desc(localized.getString(resource)).pkg(app.packageName)
        fun clickTab(resource: Int) {
            checkNotNull(device.wait(Until.findObject(text(resource)), 10_000)).click()
            val deadline = android.os.SystemClock.uptimeMillis() + 5_000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                var node = device.findObject(text(resource))
                while (node != null) {
                    if (node.isSelected) return
                    node = node.parent
                }
                android.os.SystemClock.sleep(100)
            }
            error("Navigation tab did not become selected: " + localized.getString(resource))
        }
        fun assertScanBlockedAndHistoryWorks() {
            for (tab in listOf(R.string.tab_snap_verify, R.string.tab_live_scan, R.string.tab_video_audit)) {
                clickTab(tab)
                check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
                check(!device.hasObject(desc(R.string.btn_capture)))
                check(!device.hasObject(desc(R.string.btn_import_photo)))
                check(!device.hasObject(text(R.string.btn_import_video)))
            }
            clickTab(R.string.tab_history)
            check(device.wait(Until.hasObject(text(R.string.history_title)), 15_000))
            check(!device.hasObject(text(R.string.model_init_failed_title)))
            clickTab(R.string.tab_snap_verify)
            check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 15_000))
        }
        fun launchFreshActivity() = app.startActivity(Intent(app, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        ))
        fun retryAndCheck() {
            checkNotNull(device.wait(Until.findObject(text(R.string.model_retry).enabled(true)), 10_000)).click()
            check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
            check(!device.hasObject(text(R.string.model_init_failed_title)))
        }

        // Only the disposable emulator package's private test files are modified.
        // A nonempty invalid parameter magic must fail NCNN loading after asset
        // path preparation, rather than exercising the missing-file branch.
        val models = File(app.filesDir, "models").apply { mkdirs() }
        val param = File(models, "model.ncnn.param")
        val bin = File(models, "model.ncnn.bin")
        param.writeText("0\n")
        bin.writeBytes(byteArrayOf(0))
        @Suppress("DEPRECATION")
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionCode
        check(app.getSharedPreferences("model_asset_prefs", 0).edit()
            .putInt("extracted_version_code", version).commit())

        launchFreshActivity()
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 30_000)) {
            "Native load failure was not shown in the selected language"
        }
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language native_failure_history_accessible_scan_blocked")

        // Delete only the two exact synthetic fixtures to restore packaged assets.
        check(param.readText() == "0\n")
        check(bin.readBytes().contentEquals(byteArrayOf(0)))
        check(param.delete() && bin.delete())
        retryAndCheck()
        check(param.length() > 2 && bin.length() > 1)
        val engine = (app.applicationContext as ShelfPulseApplication).nativeEngine
        check(engine.modelReady.value)
        Log.i("ShelfPulseStartupQA", "startup=$language retry_restored_model_audit_visible")

        // Backend reload clears the existing network before reading the files.
        // Corrupt only this emulator package's own parameter copy and force CPU
        // reload. This is a real native load failure, not a GPU speed test.
        param.writeText("0\n")
        check(!engine.setBackend(false))
        check(!engine.modelReady.value)
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language backend_failure_history_accessible_scan_blocked")

        // Recreating the activity in the same process must reattempt the failed
        // native model, rather than reusing the previous successful readiness.
        launchFreshActivity()
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 30_000))
        check(!engine.modelReady.value)
        assertScanBlockedAndHistoryWorks()
        Log.i("ShelfPulseStartupQA", "startup=$language recreated_after_backend_failure")
        check(param.readText() == "0\n")
        check(param.delete())
        retryAndCheck()
        check(engine.modelReady.value && param.length() > 2)
        Log.i("ShelfPulseStartupQA", "startup=$language backend_retry_restored_model")
    }
}
