package com.shelfpulse.ai

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Synthetic cache files/ledger with production Activity and Compose controls.
 * No actual APK or installer permission, no network fetch or real inventory. */
@RunWith(AndroidJUnit4::class)
class OtaCacheActualFixtureTest {
    @Suppress("DEPRECATION")
    @Test fun missingAndRetainedSelectionRecovery(): Unit = runBlocking(Dispatchers.IO) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(language))
        })
        val device = UiDevice.getInstance(inst)
        val prefs = app.getSharedPreferences("ota_preferences", Context.MODE_PRIVATE)
        val ledger = app.getSharedPreferences("ota_handoffs", Context.MODE_PRIVATE)
        val dir = File(app.cacheDir, "verified-updates")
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
        val beforePermission = app.packageManager.canRequestPackageInstalls()
        data class NetworkState(val active: Boolean, val wifi: Boolean, val validated: Boolean, val unmetered: Boolean) {
            val offlineForUpdater get() = !active || !wifi || !validated || !unmetered
        }
        fun networkState(): NetworkState {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val cap = active?.let { cm?.getNetworkCapabilities(it) }
            return NetworkState(active != null, cap?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
                cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true)
        }
        fun offline() = networkState().offlineForUpdater
        fun requireOffline(label: String) {
            val evidence = networkState()
            check(evidence.offlineForUpdater) {
                "$label: " + evidence
            }
        }
        suspend fun awaitOfflinePrecondition() {
            try {
                withTimeout(20_000) {
                    var stable = 0
                    while (stable < 3) {
                        stable = if (offline()) stable + 1 else 0
                        delay(250)
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                val state = networkState()
                Log.e("ShelfPulseOtaQA", "ota=$language precondition active=" + state.active +
                    " wifi=" + state.wifi + " validated=" + state.validated + " unmetered=" + state.unmetered)
                throw AssertionError("Offline Wi-Fi admission did not become stable; test stopped before opt-in", e)
            }
            requireOffline("precondition")
            Log.i("ShelfPulseOtaQA", "ota=$language target_offline_precondition_verified")
        }
        fun text(id: Int) = By.text(localized.getString(id)).pkg(app.packageName)
        fun desc(id: Int) = By.desc(localized.getString(id)).pkg(app.packageName)
        suspend fun await(label: String, predicate: () -> Boolean) {
            try { withTimeout(35_000) { while (!predicate()) delay(50) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("Timeout: $label ($language)", e) }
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
        fun swipe(down: Boolean) {
            val x = device.displayWidth / 2
            val low = device.displayHeight * 70 / 100
            val high = device.displayHeight * 38 / 100
            check(device.swipe(x, if (down) low else high, x, if (down) high else low, 18))
            SystemClock.sleep(180)
        }
        fun visible(selector: BySelector): UiObject2 {
            repeat(12) { attempt ->
                val node = device.findObject(selector)
                if (node != null && !node.visibleBounds.isEmpty) return node
                swipe(attempt < 5)
            }
            error("Expected visible updater element ($language)")
        }
        fun action(id: Int): UiObject2 {
            var node: UiObject2? = visible(text(id))
            while (node != null) {
                if (node.isClickable && node.isEnabled && !node.visibleBounds.isEmpty) return node
                node = node.parent
            }
            error("Expected enabled exact updater action $id")
        }
        fun switch(): UiObject2 {
            visible(text(R.string.ota_auto_check))
            val found = device.findObjects(By.checkable(true).pkg(app.packageName))
                .filter { it.isEnabled && !it.visibleBounds.isEmpty }
            check(found.size == 1) { "Expected one update consent switch, found " + found.size }
            return found.single()
        }
        fun history() {
            val nav = device.findObject(desc(R.string.tab_history)) ?: visible(text(R.string.tab_history))
            var candidate: UiObject2? = nav
            while (candidate != null) {
                if (candidate.isClickable && candidate.isEnabled && !candidate.visibleBounds.isEmpty) {
                    candidate.click()
                    return
                }
                candidate = candidate.parent
            }
            error("History action unavailable")
        }
        fun dismissCameraPrompt() {
            repeat(6) {
                SystemClock.sleep(500)
                if (device.currentPackageName in setOf("com.google.android.permissioncontroller",
                        "com.android.permissioncontroller", "com.google.android.packageinstaller",
                        "com.android.packageinstaller")) device.pressBack()
            }
        }
        awaitOfflinePrecondition()
        check(!prefs.contains("auto_check") && !prefs.contains("last_auto_check"))
        check(ledger.all.isEmpty())
        check(!dir.exists() || dir.listFiles().orEmpty().isEmpty())
        assertFalse(app.appUpdater.autoCheckEnabled.value)
        val storage = app.database.portableInventoryDao()
        check(storage.countRestoreSessions() == 0L && storage.countRestoreCatalog() == 0L)
        val updater = app.appUpdater
        val readyField = AppUpdater::class.java.getDeclaredField("ready").apply { isAccessible = true }
        val jobField = AppUpdater::class.java.getDeclaredField("job").apply { isAccessible = true }
        fun drained(): Boolean {
            var result = false
            inst.runOnMainSync { result = (jobField.get(updater) as? kotlinx.coroutines.Job)?.isCompleted != false }
            return result
        }
        val statusField = AppUpdater::class.java.getDeclaredField("mutable").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val status = statusField.get(updater) as MutableStateFlow<AppUpdater.Status>

        inst.runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
        var first: MainActivity? = null
        try {
            first = inst.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            dismissCameraPrompt()
            await("resumed app") { latest.get() != null && device.currentPackageName == app.packageName }
            inst.runOnMainSync { LocaleHelper.setLanguage(language) }
            dismissCameraPrompt()
            await("localized app") { actualLocale() && device.currentPackageName == app.packageName }
            history()
            action(R.string.ota_title).click()
            visible(text(R.string.ota_idle))
            check(dir.isDirectory || dir.mkdirs())

            val payload = byteArrayOf(17, 23, 42)
            val digest = ReleaseContract.sha(payload)
            val synthetic = ReleaseContract.Release(15L, "2.5.1", "v2.5.1",
                ReleaseContract.tagged("v2.5.1", ReleaseContract.APK), digest, payload.size.toLong(),
                "ab".repeat(32), "Synthetic cache fixture")
            val missing = File(dir, "update-101.handoff.apk")
            val retained = File(dir, "update-102.handoff.apk").apply { writeBytes(payload) }
            val marker = ReleaseContract.Handoff(synthetic.versionCode, digest).encoded()
            check(ledger.edit().putString(missing.name, marker).putString(retained.name, marker).commit())
            val beforeLedger = ledger.all.toMap()
            check(!missing.exists())
            fun seedSelected(file: File) {
                inst.runOnMainSync {
                    readyField.set(updater, file)
                    status.value = AppUpdater.Status(AppUpdater.Phase.READY, synthetic, 100,
                        cached = true, handedOff = true)
                }
            }

            seedSelected(missing)
            action(R.string.ota_verify_again).click()
            await("known missing selection reset") {
                val current = updater.state.value
                current.phase == AppUpdater.Phase.AVAILABLE && !current.cached && !current.handedOff && drained()
            }
            visible(text(R.string.ota_available))
            action(R.string.ota_download) // Existence proves retry is actionable; do not download.
            check(ledger.all == beforeLedger)
            check(!missing.exists() && retained.readBytes().contentEquals(payload))
            check(dir.listFiles().orEmpty().map { it.name } == listOf(retained.name))
            Log.i("ShelfPulseOtaQA", "ota=$language actual_missing_handoff_released_ledger_and_old_file_unchanged")

            seedSelected(retained)
            action(R.string.ota_verify_again).click()
            // Synthetic bytes are deliberately invalid as an APK. Real archive
            // verification must fail without removing a protected path.
            await("invalid synthetic retained archive") {
                updater.state.value.phase in setOf(AppUpdater.Phase.INVALID, AppUpdater.Phase.FAILED) &&
                    updater.state.value.cached && updater.state.value.handedOff && drained()
            }
            check(ledger.all == beforeLedger && retained.readBytes().contentEquals(payload))
            requireOffline("before explicit retained selection refresh")
            action(R.string.ota_check_keep_handoff).click()
            // This test APK has an emulator package ID, so production discovery
            // rejects it before fetching. Do not claim a real release fetch.
            await("selected handoff released by explicit refresh") {
                val current = updater.state.value
                current.phase == AppUpdater.Phase.INVALID && !current.cached && !current.handedOff && drained()
            }
            visible(text(R.string.ota_invalid))
            action(R.string.ota_check)
            check(ledger.all == beforeLedger && retained.readBytes().contentEquals(payload))
            check(!missing.exists() && dir.listFiles().orEmpty().map { it.name } == listOf(retained.name))
            check(app.packageManager.canRequestPackageInstalls() == beforePermission)
            check(storage.countRestoreSessions() == 0L && storage.countRestoreCatalog() == 0L)
            check(offline())
            Log.i("ShelfPulseOtaQA", "ota=$language actual_explicit_refresh_retained_handoff_ledger_unchanged_emulator_identity_guard")
            // Simulate only the newer B feed metadata and quota result: no network.
            // The retained A bytes and ledger remain exact; emulator identity
            // must reject these synthetic bytes without removing B or A.
            val newer = ReleaseContract.Release(16L, "2.5.2", "v2.5.2",
                ReleaseContract.tagged("v2.5.2", ReleaseContract.APK), "cd".repeat(32),
                ReleaseContract.MAX_APK, "ab".repeat(32), "Synthetic newer feed")
            inst.runOnMainSync {
                check(readyField.get(updater) == null)
                status.value = AppUpdater.Status(AppUpdater.Phase.PROTECTED, newer)
            }
            visible(text(R.string.ota_cache_limit_recovery))
            action(R.string.ota_retry_retained).click()
            await("retained recovery safely rejected synthetic archive") {
                val current = updater.state.value
                current.phase == AppUpdater.Phase.RETAINED_UNAVAILABLE && !current.cached &&
                    !current.handedOff && !current.retainedSelection && drained()
            }
            visible(text(R.string.ota_retained_unavailable))
            assertEquals(newer, updater.state.value.release)
            action(R.string.ota_download) // B remains a manual option; never download.
            action(R.string.ota_check)
            action(R.string.ota_retry_retained)
            check(ledger.all == beforeLedger && retained.readBytes().contentEquals(payload))
            check(!missing.exists() && dir.listFiles().orEmpty().map { it.name } == listOf(retained.name))
            check(app.packageManager.canRequestPackageInstalls() == beforePermission && offline())
            check(device.currentPackageName == app.packageName)
            Log.i("ShelfPulseOtaQA", "ota=$language actual_newer_B_quota_retained_A_retry_guard_preserves_both")
            // Simulate fresh process-selection state while preserving the
            // on-disk ledger, without claiming an actual process restart.
            inst.runOnMainSync { status.value = AppUpdater.Status(AppUpdater.Phase.IDLE) }
            visible(text(R.string.ota_idle))
            action(R.string.ota_retry_retained).click()
            await("restart-style retained retry safely unavailable") {
                val current = updater.state.value
                current.phase == AppUpdater.Phase.RETAINED_UNAVAILABLE && current.release == null &&
                    !current.cached && !current.handedOff && !current.retainedSelection && drained()
            }
            visible(text(R.string.ota_retained_unavailable))
            action(R.string.ota_check)
            check(ledger.all == beforeLedger && retained.readBytes().contentEquals(payload))
            check(!missing.exists() && dir.listFiles().orEmpty().map { it.name } == listOf(retained.name))
            check(app.packageManager.canRequestPackageInstalls() == beforePermission && offline())
            Log.i("ShelfPulseOtaQA", "ota=$language actual_restart_style_retained_retry_guard_keeps_ledger")


        } finally {
            inst.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callback)
                (latest.get() ?: first)?.finish()
            }
        }
        Unit
    }
}
