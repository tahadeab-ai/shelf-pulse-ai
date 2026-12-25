package com.shelfpulse.ai

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.shelfpulse.ai.data.remote.ProductLookupResult
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.components.BarcodeScanSheetContent
import com.shelfpulse.ai.ui.theme.ShelfPulseTheme
import com.shelfpulse.ai.ui.util.LocaleHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

/** Actual shared production Compose sheet, hosted in a disposable Activity.
 * Only its explicit lookup callback is synthetic; no external request or
 * actual inventory/catalog mutation is performed. */
@RunWith(AndroidJUnit4::class)
class BarcodeLookupUiFixtureTest {
    private data class Confirmed(val barcode: String, val name: String, val brand: String, val stock: Int, val price: Double)

    @Test fun delayedLookupCannotRelinkEditedBarcodeInActualSheet(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(language))
        })
        val portable = app.database.portableInventoryDao()
        check(portable.countRestoreSessions() == 0L && portable.countRestoreCatalog() == 0L)
        val device = UiDevice.getInstance(instrumentation)
        val barcodeA = "1111111111111"
        val barcodeB = "2222222222222"
        val initialName = "Synthetic manual A"
        val manualName = "Synthetic edited name"
        val staleName = "Synthetic stale A"
        val freshName = "Synthetic current B"
        val freshBrand = "Synthetic current brand"
        val requestsA = AtomicInteger()
        val requestsB = AtomicInteger()
        val unexpectedRequests = AtomicInteger()
        val enteredA = CompletableDeferred<Unit>()
        val enteredB = CompletableDeferred<Unit>()
        val returnedA = CompletableDeferred<Unit>()
        val replyA = CompletableDeferred<Result<ProductLookupResult>>()
        val replyB = CompletableDeferred<Result<ProductLookupResult>>()
        val confirmed = CompletableDeferred<Confirmed>()
        val latest = AtomicReference<MainActivity?>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) { if (a is MainActivity) latest.set(a) }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (a is MainActivity) latest.compareAndSet(a, null) }
        }
        var first: MainActivity? = null
        fun text(id: Int) = By.text(localized.getString(id)).pkg(app.packageName)
        fun desc(id: Int) = By.desc(localized.getString(id)).pkg(app.packageName)
        fun swipe(down: Boolean) {
            val x = device.displayWidth / 2
            val low = device.displayHeight * 68 / 100
            val high = device.displayHeight * 38 / 100
            check(device.swipe(x, if (down) low else high, x, if (down) high else low, 18))
            SystemClock.sleep(200)
        }
        fun visible(selector: BySelector): UiObject2 {
            repeat(12) { attempt ->
                val node = device.findObject(selector)
                if (node != null && !node.visibleBounds.isEmpty) return node
                swipe(attempt < 5)
            }
            error("Expected visible sheet element ($language)")
        }
        fun edit(value: String): UiObject2 =
            visible(By.clazz("android.widget.EditText").text(value).pkg(app.packageName))
        fun action(id: Int, expectedEnabled: Boolean): UiObject2 {
            val selector = text(id)
            var observed = "missing label"
            repeat(12) { attempt ->
                var node = device.findObject(selector)
                while (node != null) {
                    observed = "${node.className} enabled=${node.isEnabled} clickable=${node.isClickable}"
                    if (node.className == "android.widget.Button" || node.isClickable) {
                        if (!node.visibleBounds.isEmpty && node.isEnabled == expectedEnabled &&
                            (!expectedEnabled || node.isClickable)) return node
                        break
                    }
                    node = node.parent
                }
                swipe(attempt < 5)
            }
            error("Sheet action $id expected enabled=$expectedEnabled ($language): $observed")
        }
        fun lookupAction(): UiObject2 {
            val wanted = localized.getString(R.string.btn_lookup_online)
            var observed = "missing icon"
            repeat(12) { attempt ->
                val node = device.findObject(desc(R.string.btn_lookup_online))
                if (node != null && !node.visibleBounds.isEmpty && node.isEnabled) {
                    var candidate: UiObject2? = node
                    val chain = mutableListOf<String>()
                    while (candidate != null) {
                        chain += "${candidate.className} enabled=${candidate.isEnabled} clickable=${candidate.isClickable}"
                        if (candidate.className == "android.widget.Button" && candidate.isEnabled &&
                            candidate.isClickable && !candidate.visibleBounds.isEmpty) return candidate
                        // Never tap the surrounding editable field just because
                        // it happens to be a clickable ancestor.
                        if (candidate.className == "android.widget.EditText") break
                        candidate = candidate.parent
                    }
                    observed = chain.joinToString(" > ")
                    // Exact visible trailing icon semantics are a legitimate
                    // targeted UI action even when Compose merges the Button's role.
                    if (node.className != "android.widget.EditText" && node.contentDescription == wanted)
                        return node
                }
                swipe(attempt < 5)
            }
            error("Lookup icon unavailable ($language): $observed")
        }
        fun clickEditedLookupSemantics() {
            // The previous B center tap did not admit a request. Preserve the
            // real visible sheet and use its unique actionable accessibility
            // node instead of guessing a pointer target after edit/scroll.
            lookupAction()
            instrumentation.waitForIdleSync()
            val automation = instrumentation.uiAutomation
            val wanted = localized.getString(R.string.btn_lookup_online)
            val roots = (listOfNotNull(automation.rootInActiveWindow) +
                automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .mapNotNull { it.root })
                .filter { it.packageName?.toString() == app.packageName }.distinct()
            check(roots.isNotEmpty()) { "No app-owned accessibility root ($language)" }
            val candidates = mutableListOf<AccessibilityNodeInfo>()
            val seen = mutableSetOf<AccessibilityNodeInfo>()
            val observed = mutableListOf<String>()
            val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
            roots.forEach { pending.addLast(it) }
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (!seen.add(node)) continue
                check(seen.size <= 400) { "Lookup accessibility search exceeded bound ($language)" }
                if (node.packageName?.toString() != app.packageName) continue
                if (node.isVisibleToUser && node.contentDescription?.toString() == wanted) {
                    var current: AccessibilityNodeInfo? = node
                    for (depth in 0..5) {
                        val candidate = current ?: break
                        val role = candidate.className?.toString().orEmpty()
                        if (candidate.packageName?.toString() != app.packageName ||
                            candidate.isEditable || role == "android.widget.EditText") break
                        val hasClick = candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                        observed += "$role enabled=${candidate.isEnabled} clickable=${candidate.isClickable} action=$hasClick"
                        if (candidate.isVisibleToUser && candidate.isEnabled && candidate.isClickable &&
                            hasClick && (depth == 0 || role == "android.widget.Button")) {
                            candidates += candidate
                            break
                        }
                        current = candidate.parent
                    }
                }
                for (index in 0 until node.childCount) node.getChild(index)?.let { pending.addLast(it) }
            }
            val unique = candidates.distinct()
            check(unique.size == 1) {
                "Expected exactly one actionable lookup node ($language); count=${unique.size}; roles=$observed"
            }
            val target = unique.single()
            check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                "Lookup accessibility action rejected ($language)"
            }
            Log.i("ShelfPulseBarcodeQA", "barcode=$language edited_lookup_accessibility_click_accepted")
        }
        fun fieldMatches(value: String) = device.hasObject(
            By.clazz("android.widget.EditText").text(value).pkg(app.packageName))
        suspend fun <T> awaitDeferred(phase: String, deferred: CompletableDeferred<T>): T {
            try { return withTimeout(10_000) { deferred.await() } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                val evidence = runCatching {
                    "callsA=${requestsA.get()} callsB=${requestsB.get()} unexpected=${unexpectedRequests.get()} " +
                        "fieldA=${fieldMatches(barcodeA)} fieldB=${fieldMatches(barcodeB)} " +
                        "manualName=${fieldMatches(manualName)} currentName=${fieldMatches(freshName)} " +
                        "pendingLabel=${device.hasObject(text(R.string.msg_lookup_in_progress))} " +
                        "lookupIcon=${device.hasObject(desc(R.string.btn_lookup_online))}"
                }.getOrDefault("known field probes unavailable")
                Log.e("ShelfPulseBarcodeQA", "barcode=$language phase=$phase $evidence")
                throw AssertionError("Timeout: $phase ($language); $evidence", failure)
            }
        }
        suspend fun await(label: String, predicate: () -> Boolean) {
            try { withTimeout(35_000) { while (!predicate()) delay(50) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("Timeout: $label ($language)", e) }
        }
        fun actualLocale(): Boolean {
            var ready = false
            instrumentation.runOnMainSync {
                val host = latest.get()
                ready = host != null && !host.isDestroyed &&
                    host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    host.resources.configuration.locales.get(0).language == language
            }
            return ready
        }
        instrumentation.runOnMainSync { app.registerActivityLifecycleCallbacks(callbacks) }
        try {
            first = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ) as MainActivity
            await("resumed Activity") { latest.get() != null && device.currentPackageName == app.packageName }
            instrumentation.runOnMainSync { LocaleHelper.setLanguage(language) }
            await("actual localized Activity") { actualLocale() && device.currentPackageName == app.packageName }
            instrumentation.runOnMainSync {
                val host = requireNotNull(latest.get())
                // Replace only this disposable fixture host's content with the
                // same real BarcodeScanSheet content used by production.
                host.setContent {
                    ShelfPulseTheme {
                        var shown by remember { mutableStateOf(true) }
                        if (shown) {
                            BarcodeScanSheetContent(initialBarcode = barcodeA, initialProductName = initialName,
                                initialExpectedStock = 7, initialUnitPrice = 1.75,
                                onDismiss = { shown = false },
                                onConfirm = { barcode, name, brand, stock, price ->
                                    check(confirmed.complete(Confirmed(barcode, name, brand, stock, price)))
                                    shown = false
                                },
                                lookupProduct = { barcode ->
                                    when (barcode) {
                                        barcodeA -> {
                                            requestsA.incrementAndGet()
                                            if (!enteredA.complete(Unit)) {
                                                Result.failure(IllegalStateException("Duplicate synthetic A request"))
                                            } else {
                                                // Deliberately non-cooperative fake transport: a
                                                // cancelled A response can still reach its caller.
                                                withContext(NonCancellable) {
                                                    val result = replyA.await()
                                                    returnedA.complete(Unit)
                                                    result
                                                }
                                            }
                                        }
                                        barcodeB -> {
                                            requestsB.incrementAndGet()
                                            if (!enteredB.complete(Unit)) {
                                                Result.failure(IllegalStateException("Duplicate synthetic B request"))
                                            } else replyB.await()
                                        }
                                        else -> {
                                            unexpectedRequests.incrementAndGet()
                                            Result.failure(IllegalStateException("Unexpected synthetic lookup request"))
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
            visible(text(R.string.sheet_barcode_title))
            edit(barcodeA)
            lookupAction().click()
            awaitDeferred("A lookup admission", enteredA)
            visible(text(R.string.msg_lookup_in_progress))
            assertFalse(action(R.string.btn_link_sku_confirm, false).isEnabled)
            assertFalse(confirmed.isCompleted)
            Log.i("ShelfPulseBarcodeQA", "barcode=$language first_pending_confirm_disabled")

            // A typed name edit invalidates A; editing the barcode next must
            // keep the manual text (not erase it as lookup-owned metadata).
            edit(initialName).text = manualName
            edit(manualName)
            edit(barcodeA).text = barcodeB
            edit(barcodeB)
            edit(manualName)
            check(action(R.string.btn_link_sku_confirm, true).isEnabled)
            assertFalse(confirmed.isCompleted)
            // Bring the exact edited barcode and its own trailing lookup
            // icon into view after scrolling to check Confirm.
            edit(barcodeB)
            Log.i("ShelfPulseBarcodeQA", "barcode=$language edited_fields_verified_before_B_lookup")
            clickEditedLookupSemantics()
            awaitDeferred("B lookup admission", enteredB)
            visible(text(R.string.msg_lookup_in_progress))
            assertFalse(action(R.string.btn_link_sku_confirm, false).isEnabled)
            edit(manualName)
            Log.i("ShelfPulseBarcodeQA", "barcode=$language manual_edit_and_new_pending_verified")
            // B succeeds first. A returns after B's result despite its earlier
            // cancellation; neither old metadata nor old status may replace B.
            replyB.complete(Result.success(ProductLookupResult(barcodeB, freshName, freshBrand)))
            edit(freshName)
            edit(freshBrand)
            check(action(R.string.btn_link_sku_confirm, true).isEnabled)
            replyA.complete(Result.success(ProductLookupResult(barcodeA, staleName, "Synthetic stale brand")))
            awaitDeferred("late A transport return", returnedA)
            instrumentation.waitForIdleSync()
            edit(barcodeB)
            edit(freshName)
            edit(freshBrand)
            assertFalse(confirmed.isCompleted)
            Log.i("ShelfPulseBarcodeQA", "barcode=$language delayed_old_response_rejected_visible_B")
            action(R.string.btn_link_sku_confirm, true).click()
            val result = awaitDeferred("explicit confirmation callback", confirmed)
            assertEquals(barcodeB, result.barcode)
            assertEquals(freshName, result.name)
            assertEquals(freshBrand, result.brand)
            assertEquals(1, requestsA.get())
            assertEquals(1, requestsB.get())
            assertEquals(0, unexpectedRequests.get())
            assertEquals(7, result.stock)
            assertEquals(1.75, result.price, 0.0)
            assertEquals(0L, portable.countRestoreSessions())
            assertEquals(0L, portable.countRestoreCatalog())
            Log.i("ShelfPulseBarcodeQA", "barcode=$language pending_disabled_manual_edit_old_response_rejected_exact_confirm_verified")
        } finally {
            replyA.complete(Result.failure(IllegalStateException("Synthetic fixture ended")))
            replyB.complete(Result.failure(IllegalStateException("Synthetic fixture ended")))
            instrumentation.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callbacks)
                (latest.get() ?: first)?.finish()
            }
        }
        Unit
    }
}
