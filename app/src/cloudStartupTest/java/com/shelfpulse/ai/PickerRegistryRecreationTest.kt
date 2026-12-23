package com.shelfpulse.ai

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Controlled synthetic ActivityResult through the actual AndroidX registry.
 * No real system-picker selection, private media, or network.
 */
@RunWith(AndroidJUnit4::class)
class PickerRegistryRecreationTest {
    @Test fun retainedPhotoResultIsNotLostDuringWarmActivityStartup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.shelfpulse.ai.emulator")
        val lang = checkNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(lang == "ar" || lang == "en")
        val locales = LocaleList.forLanguageTags(lang)
        checkNotNull(context.getSystemService(LocaleManager::class.java)).applicationLocales = locales
        val localized = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocales(locales) })
        val device = UiDevice.getInstance(inst)
        fun text(res: Int) = By.text(localized.getString(res)).pkg(context.packageName)
        fun desc(res: Int) = By.desc(localized.getString(res)).pkg(context.packageName)
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < end) {
                if (condition()) return
                SystemClock.sleep(80)
            }
            error(label)
        }
        fun tab(res: Int) {
            checkNotNull(device.wait(Until.findObject(text(res)), 10_000)).click()
            device.waitForIdle()
        }
        fun registry(activity: MainActivity): Bundle {
            val state = Bundle()
            inst.runOnMainSync { activity.activityResultRegistry.onSaveInstanceState(state) }
            return state
        }
        val keysKey = "KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS"
        val codesKey = "KEY_COMPONENT_ACTIVITY_REGISTERED_RCS"
        val launchedKey = "KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS"
        val application = context.applicationContext as ShelfPulseApplication
        val engine = application.nativeEngine
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        check(device.wait(Until.hasObject(desc(R.string.btn_import_photo)), 45_000))
        lateinit var snap: SnapVerifyViewModel
        inst.runOnMainSync {
            snap = ViewModelProvider(activity)[SnapVerifyViewModel::class.java]
            val initial = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
            check(snap.processImportedBitmap(initial, snap.captureModelEpoch()))
        }
        await("Initial real NCNN review not ready") { snap.uiState.value.canSaveResult }
        val oldGeneration = snap.uiState.value.generation
        val detector = checkNotNull(snap.captureModelEpoch())
        tab(R.string.tab_history)
        check(device.wait(Until.hasObject(text(R.string.history_title)), 10_000))
        val historyKeys = checkNotNull(registry(activity).getStringArrayList(keysKey)).toSet()
        tab(R.string.tab_snap_verify)
        check(device.wait(Until.hasObject(text(R.string.btn_import_photo)), 10_000))
        val bundle = registry(activity)
        val keys = checkNotNull(bundle.getStringArrayList(keysKey))
        val codes = checkNotNull(bundle.getIntegerArrayList(codesKey))
        val photoKey = (keys.toSet() - historyKeys).single()
        val requestCode = codes[keys.indexOf(photoKey)]
        // Controlled launch record through actual AndroidX saved-state API.
        inst.runOnMainSync {
            check(snap.beginPicker())
            bundle.putStringArrayList(launchedKey, arrayListOf(photoKey))
            activity.activityResultRegistry.onRestoreInstanceState(bundle)
        }

        val img = File(context.cacheDir, "synthetic-picker-recreation.png")
        Bitmap.createBitmap(192, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }.let { bitmap ->
            img.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", img)
        val newActivity = CompletableDeferred<MainActivity>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) { if (a is MainActivity && a !== activity) newActivity.complete(a) }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lockHolder = Thread {
            synchronized(application.modelStartupGate) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }.apply { start() }
        check(entered.await(5, TimeUnit.SECONDS))
        try {
            inst.runOnMainSync {
                application.registerActivityLifecycleCallbacks(callbacks)
                activity.recreate()
            }
            val next = runBlocking { withTimeout(12_000) { newActivity.await() } }
            check(device.wait(Until.hasObject(text(R.string.model_loading)), 10_000))
            check(device.wait(Until.hasObject(text(R.string.btn_save_session)), 10_000))
            inst.runOnMainSync {
                check(ViewModelProvider(next)[SnapVerifyViewModel::class.java] === snap)
                check(snap.captureModelEpoch() == detector && engine.modelReady.value)
                val restored = Bundle()
                next.activityResultRegistry.onSaveInstanceState(restored)
                check(checkNotNull(restored.getStringArrayList(keysKey)).contains(photoKey))
                check(next.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri)))
            }
            inst.sendStatus(2, Bundle().apply { putString("picker_registry", "$lang registry_result_dispatched_while_warm_startup_pending") })
        } finally {
            release.countDown()
            lockHolder.join(5_000)
            inst.runOnMainSync { application.unregisterActivityLifecycleCallbacks(callbacks) }
        }
        try {
            await("Valid retained picker URI was discarded or stranded", 30_000) {
                val s = snap.uiState.value
                s.generation != oldGeneration && s.canSaveResult &&
                    s.capturedBitmap?.width == 192 && s.capturedBitmap?.height == 128
            }
            check(snap.captureModelEpoch() == detector)
            inst.sendStatus(2, Bundle().apply { putString("picker_registry", "$lang retained_picker_result_processed_after_ready") })
        } finally { img.delete() }
    }
}
