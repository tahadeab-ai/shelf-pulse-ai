package com.shelfpulse.ai

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.util.LocaleHelper
import com.shelfpulse.ai.update.AppUpdater
import com.shelfpulse.ai.update.ReleaseContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/** Actual Compose dialog on an isolated emulator. The other owner and APK
 * bytes are synthetic: tests the wrong-owner guard and explicit re-verification
 * without opening an installer, giving a URI grant, or granting permissions. */
@RunWith(AndroidJUnit4::class)
class OtaOwnerUiFixtureTest {
    @Suppress("UNCHECKED_CAST", "DEPRECATION")
    @Test fun sharedReadyOffersReverificationWithoutWrongOwnerLaunch(): Unit = runBlocking(Dispatchers.IO) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(language))
        })
        val device = UiDevice.getInstance(inst)
        val updater = app.appUpdater
        val latest = AtomicReference<MainActivity?>()
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) { if (a is MainActivity) latest.set(a) }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (a is MainActivity) latest.compareAndSet(a, null) }
        }
        val readyField = AppUpdater::class.java.getDeclaredField("ready").apply { isAccessible = true }
        val ownerField = AppUpdater::class.java.getDeclaredField("verifiedOwner").apply { isAccessible = true }
        val state = AppUpdater::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            .get(updater) as MutableStateFlow<AppUpdater.Status>
        val ledger = app.getSharedPreferences("ota_handoffs", Context.MODE_PRIVATE)
        val beforePermission = app.packageManager.canRequestPackageInstalls()
        fun text(id: Int) = By.text(localized.getString(id)).pkg(app.packageName)
        fun desc(id: Int) = By.desc(localized.getString(id)).pkg(app.packageName)
        suspend fun await(label: String, predicate: () -> Boolean) {
            try { withTimeout(35_000) { while (!predicate()) delay(50) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("Timeout: " + label, e) }
        }
        fun actualLocale(): Boolean {
            var matched = false
            inst.runOnMainSync {
                val host = latest.get()
                matched = host != null && !host.isDestroyed &&
                    host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    host.resources.configuration.locales.get(0).language == language
            }
            return matched
        }
        fun visible(selector: BySelector): UiObject2 {
            repeat(12) { attempt ->
                val node = device.findObject(selector)
                if (node != null && !node.visibleBounds.isEmpty) return node
                val x = device.displayWidth / 2
                val low = device.displayHeight * 70 / 100
                val high = device.displayHeight * 38 / 100
                check(device.swipe(x, if (attempt < 5) low else high, x, if (attempt < 5) high else low, 18))
                SystemClock.sleep(180)
            }
            error("Expected exact updater element " + language)
        }
        fun action(id: Int): UiObject2 {
            var node: UiObject2? = visible(text(id))
            while (node != null) {
                if (node.isClickable && node.isEnabled && !node.visibleBounds.isEmpty) return node
                node = node.parent
            }
            error("Expected enabled updater action " + id)
        }
        fun dismissCameraPrompt() {
            repeat(6) {
                SystemClock.sleep(500)
                if (device.currentPackageName in setOf("com.google.android.permissioncontroller", "com.android.permissioncontroller",
                        "com.google.android.packageinstaller", "com.android.packageinstaller")) device.pressBack()
            }
        }
        check(!updater.autoCheckEnabled.value)
        val dir = File(app.cacheDir, "verified-updates")
        check(!dir.exists() || dir.listFiles()?.isEmpty() == true)
        check(ledger.all.isEmpty())
        val payload = byteArrayOf(17, 23, 42)
        val hash = ReleaseContract.sha(payload)
        val code = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
        val release = ReleaseContract.Release(code + 1L, "2.5.1", "v2.5.1",
            ReleaseContract.tagged("v2.5.1", ReleaseContract.APK), hash, payload.size.toLong(), "a".repeat(64), "Synthetic fixture")
        val wanted = ReleaseContract.Handoff(release.versionCode, hash).encoded()
        check(dir.isDirectory || dir.mkdirs())
        val handoff = File(dir, "update-201.handoff.apk").apply { writeBytes(payload) }
        check(ledger.edit().putString(handoff.name, wanted).commit())
        lateinit var otherOwner: Activity
        inst.runOnMainSync { otherOwner = Activity() }
        var first: MainActivity? = null
        inst.runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
        try {
            first = inst.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            dismissCameraPrompt()
            await("resumed") { latest.get() != null && device.currentPackageName == app.packageName }
            inst.runOnMainSync { LocaleHelper.setLanguage(language) }
            dismissCameraPrompt()
            await("locale") { actualLocale() && device.currentPackageName == app.packageName }
            var nav: UiObject2? = device.findObject(desc(R.string.tab_history)) ?: visible(text(R.string.tab_history))
            while (nav != null && (!nav.isClickable || !nav.isEnabled || nav.visibleBounds.isEmpty)) nav = nav.parent
            requireNotNull(nav).click()
            action(R.string.ota_title).click()
            val offered = AppUpdater.Status(AppUpdater.Phase.INSTALL_READY, release, 100, cached = true, handedOff = true)
            inst.runOnMainSync {
                readyField.set(updater, handoff)
                ownerField.set(updater, WeakReference(otherOwner))
                state.value = offered
            }
            visible(text(R.string.ota_install_ready))
            action(R.string.ota_verify_again)
            action(R.string.ota_check_keep_handoff)
            action(R.string.ota_open_installer).click()
            inst.waitForIdleSync()
            assertEquals(offered, updater.state.value)
            assertSame(otherOwner, (ownerField.get(updater) as WeakReference<*>).get())
            assertTrue(handoff.readBytes().contentEquals(payload))
            assertEquals(wanted, ledger.getString(handoff.name, null))
            assertEquals(app.packageName, device.currentPackageName)
            Log.i("ShelfPulseOtaOwnerQA", "owner=" + language + " shared_ready_wrong_owner_blocked_bilingual_retry_visible")
            // Re-verification is an actual action from the new resumed host.
            // Synthetic bytes must fail identity validation, never open installer.
            action(R.string.ota_verify_again).click()
            await("synthetic APK rejection") { updater.state.value.phase == AppUpdater.Phase.INVALID }
            visible(text(R.string.ota_invalid))
            assertNull(ownerField.get(updater))
            assertTrue(handoff.readBytes().contentEquals(payload))
            assertEquals(wanted, ledger.getString(handoff.name, null))
            assertEquals(beforePermission, app.packageManager.canRequestPackageInstalls())
            assertEquals(app.packageName, device.currentPackageName)
            Log.i("ShelfPulseOtaOwnerQA", "owner=" + language + " reverify_current_host_rejects_invalid_keeps_handoff_no_installer")
        } finally {
            inst.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callback)
                readyField.set(updater, null)
                ownerField.set(updater, null)
                state.value = AppUpdater.Status(AppUpdater.Phase.IDLE)
                (latest.get() ?: first)?.finish()
            }
            // Synthetic disposable test bytes only.
            check(ledger.edit().remove(handoff.name).commit())
            check(handoff.delete())
        }
        Unit
    }
}
