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

        app.startActivity(Intent(app, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        ))
        check(device.wait(Until.hasObject(text(R.string.model_init_failed_title)), 30_000)) {
            "Native load failure was not shown in the selected language"
        }
        check(!device.hasObject(text(R.string.tab_snap_verify)))
        check(!device.hasObject(text(R.string.tab_live_scan)))
        check(!device.hasObject(text(R.string.tab_video_audit)))
        Log.i("ShelfPulseStartupQA", "startup=$language native_failure_visible_no_audit")

        // Confirm these are still the exact synthetic files, then remove them so
        // Retry must re-extract and load the real verified packaged model.
        check(param.readText() == "0\n")
        check(bin.readBytes().contentEquals(byteArrayOf(0)))
        check(param.delete() && bin.delete())
        checkNotNull(device.wait(Until.findObject(text(R.string.model_retry).enabled(true)), 10_000)).click()
        check(device.wait(Until.hasObject(text(R.string.tab_live_scan)), 45_000)) {
            "Audit navigation did not become available after the real model retry"
        }
        check(device.hasObject(text(R.string.tab_snap_verify)))
        check(!device.hasObject(text(R.string.model_init_failed_title)))
        check(param.length() > 2 && bin.length() > 1)
        Log.i("ShelfPulseStartupQA", "startup=$language retry_restored_model_audit_visible")
    }
}
