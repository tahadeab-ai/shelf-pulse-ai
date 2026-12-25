package com.shelfpulse.ai

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** A synthetic untrusted external MIME handler in the instrumentation APK.
 * The test verifies discovery only, never launches or grants data to it. */
class OtaTestViewer : Activity()

/** Actual disposable Activity, production UI, app prefs, filesystem and PM
 * resolver. Handoff marker/bytes are synthetic, not an APK. No actual
 * installer launch, unknown-source authorization, release fetch or install. */
@RunWith(AndroidJUnit4::class)
class OtaActualFixtureTest {
    @Suppress("DEPRECATION")
    @Test fun realOfflineUpdateUiAndProtectedCache(): Unit = runBlocking(Dispatchers.IO) {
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
        assertFalse(app.appUpdater.autoCheckEnabled.value)
        val storage = app.database.portableInventoryDao()
        check(storage.countRestoreSessions() == 0L && storage.countRestoreCatalog() == 0L)
        val syntheticUri = Uri.parse("content://" + app.packageName + ".updates/verified_updates/synthetic.apk")
        val candidateIntent = Intent(Intent.ACTION_VIEW).setDataAndType(syntheticUri, "application/vnd.android.package-archive")
        val resolved = app.packageManager.queryIntentActivities(candidateIntent, PackageManager.MATCH_DEFAULT_ONLY)
        val fake = resolved.filter { it.activityInfo?.name == OtaTestViewer::class.java.name }
        check(fake.size == 1) { "Synthetic external MIME handler not visible" }
        val info = requireNotNull(fake.single().activityInfo)
        check(info.exported && requireNotNull(info.applicationInfo).flags and
            (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)
        val mapped = resolved.mapNotNull { row ->
            val a = row.activityInfo ?: return@mapNotNull null
            val ai = a.applicationInfo ?: return@mapNotNull null
            ReleaseContract.InstallerCandidate(a.packageName, a.name,
                ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                a.exported, a.enabled && ai.enabled)
        }
        val expected = ReleaseContract.trustedInstaller(mapped)?.let { ComponentName(it.packageName, it.className) }
        // Reflect the existing production private resolver without a new
        // public test seam; it only queries PM, never launches/grants.
        val method = AppUpdater::class.java.getDeclaredMethod("resolveInstaller", Intent::class.java)
        method.isAccessible = true
        val actual = method.invoke(app.appUpdater, candidateIntent) as? ComponentName
        assertEquals(expected, actual)
        assertNotEquals(info.packageName, actual?.packageName)
        val syntheticTrusted = ReleaseContract.InstallerCandidate("com.android.packageinstaller", "One", true, true, true)
        assertEquals(syntheticTrusted, ReleaseContract.trustedInstaller(mapped.filter { !it.system } + syntheticTrusted))
        assertNull(ReleaseContract.trustedInstaller(listOf(syntheticTrusted,
            syntheticTrusted.copy(packageName = "com.google.android.packageinstaller"))))
        assertEquals(0, candidateIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Log.i("ShelfPulseOtaQA", "ota=$language actual_system_component_present=" + (actual != null))
        Log.i("ShelfPulseOtaQA", "ota=$language actual_pm_untrusted_excluded_synthetic_ambiguity_no_grant")

        inst.runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
        var first: MainActivity? = null
        try {
            first = inst.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            // The app normally asks for camera permission. Decline/dismiss
            // rather than granting any permission in this fixture.
            dismissCameraPrompt()
            await("resumed app") { latest.get() != null && device.currentPackageName == app.packageName }
            inst.runOnMainSync { LocaleHelper.setLanguage(language) }
            dismissCameraPrompt()
            await("localized app") { actualLocale() && device.currentPackageName == app.packageName }
            history()
            action(R.string.ota_title).click()
            visible(text(R.string.ota_idle))
            check(!switch().isChecked)
            requireOffline("before opt-in")
            switch().click()
            await("actual opt-in persisted") { prefs.getBoolean("auto_check", false) && app.appUpdater.autoCheckEnabled.value }
            check(switch().isChecked)
            check(offline() && !prefs.contains("last_auto_check"))
            Log.i("ShelfPulseOtaQA", "ota=$language actual_opt_in_offline_persisted")

            check(dir.isDirectory || dir.mkdirs())
            val payload = byteArrayOf(17, 23, 42)
            val handoff = File(dir, "update-101.handoff.apk").apply { writeBytes(payload) }
            val unknown = File(dir, "update-102.handoff.apk").apply { writeBytes(payload) }
            val obsolete = File(dir, "update-103.handoff.apk").apply { writeBytes(payload) }
            val partial = File(dir, "update-104.part.apk").apply { writeBytes(payload) }
            val ordinary = File(dir, "update-105.apk").apply { writeBytes(payload) }
            val hash = ReleaseContract.sha(payload)
            val installedCode = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode.toInt()
            check(installedCode == 14)
            check(ledger.edit().putString(handoff.name, ReleaseContract.Handoff(installedCode + 1, hash).encoded())
                .putString(obsolete.name, ReleaseContract.Handoff(installedCode, hash).encoded()).commit())
            // Actual explicit Discard: unknown/pending targets protected,
            // obsolete verified target and ordinary/staged files removed.
            action(R.string.ota_discard).click()
            await("protected cache state") { app.appUpdater.state.value.phase == AppUpdater.Phase.PROTECTED }
            check(handoff.readBytes().contentEquals(payload) && unknown.readBytes().contentEquals(payload))
            check(!obsolete.exists() && !partial.exists() && !ordinary.exists())
            check(ledger.contains(handoff.name) && !ledger.contains(obsolete.name))
            visible(text(R.string.ota_handoff_protected))
            Log.i("ShelfPulseOtaQA", "ota=$language actual_protected_handoff_retained_obsolete_and_partial_removed")

            // Recreate the actual app Activity, not a manual state reset.
            val before = requireNotNull(latest.get())
            requireOffline("before opted-in recreation")
            inst.runOnMainSync { before.recreate() }
            dismissCameraPrompt()
            await("recreated localized Activity") { latest.get() != null && latest.get() !== before &&
                device.currentPackageName == app.packageName && actualLocale() }
            // The production dialog must restore its remembered visibility.
            check(switch().isChecked)
            requireOffline("after opted-in recreation")
            check(!prefs.contains("last_auto_check"))
            check(handoff.readBytes().contentEquals(payload) && unknown.readBytes().contentEquals(payload))
            switch().click()
            await("actual opt-out persisted") { !prefs.getBoolean("auto_check", true) && !app.appUpdater.autoCheckEnabled.value }
            check(!switch().isChecked)
            Log.i("ShelfPulseOtaQA", "ota=$language actual_recreate_opt_out_and_handoff_preserved")

            // An unrecognized private cache child makes cleanup fail closed.
            // Only the test removes the synthetic foreign child; then a
            // separate explicit UI discard clears ordinary staged data.
            val blocker = File(dir, "synthetic-foreign.bin").apply { writeBytes(payload) }
            val partAgain = File(dir, "update-106.part.apk").apply { writeBytes(payload) }
            action(R.string.ota_discard).click()
            await("sticky cleanup failure") { app.appUpdater.state.value.phase == AppUpdater.Phase.CLEANUP_FAILED &&
                prefs.getBoolean("cleanup_blocked", false) }
            check(blocker.isFile && partAgain.isFile && handoff.isFile)
            visible(text(R.string.ota_cleanup_failed))
            check(!device.hasObject(text(R.string.ota_check)))
            check(blocker.delete())
            action(R.string.ota_discard).click()
            await("explicit cleanup recovered") { app.appUpdater.state.value.phase == AppUpdater.Phase.PROTECTED &&
                !prefs.getBoolean("cleanup_blocked", true) }
            check(!partAgain.exists() && handoff.readBytes().contentEquals(payload) && unknown.readBytes().contentEquals(payload))
            check(app.packageManager.canRequestPackageInstalls() == beforePermission)
            check(storage.countRestoreSessions() == 0L && storage.countRestoreCatalog() == 0L)
            check(offline())
            Log.i("ShelfPulseOtaQA", "ota=$language actual_sticky_cleanup_recovered_no_install_permission_change")
        } finally {
            inst.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callback)
                (latest.get() ?: first)?.finish()
            }
        }
        Unit
    }
}
