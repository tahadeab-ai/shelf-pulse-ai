package com.shelfpulse.ai

import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.app.LocaleManager
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.remote.ProductLookupResult
import com.shelfpulse.ai.data.remote.OpenFoodFactsClient
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.components.BarcodeScanSheetContent
import com.shelfpulse.ai.ui.theme.ShelfPulseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Diagnostic of real production Compose sheet semantics and delayed synthetic
 * lookup callbacks. Does not exercise the physical keyboard, touch hit testing,
 * scanner, external network or a real inventory confirmation recipient.
 */
@RunWith(AndroidJUnit4::class)
class BarcodeLookupComposeFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    private data class Confirmed(val barcode: String, val name: String, val brand: String, val stock: Int, val price: Double)

    @Test fun editedLookupRetainsCurrentResultThroughLatePreviousResponse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator" && Build.VERSION.SDK_INT >= 33)
        check(app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode == 13L)
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun isOffline(): Boolean {
            val active = connectivity.activeNetwork ?: return true
            return connectivity.getNetworkCapabilities(active)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        val offlineDeadline = SystemClock.elapsedRealtime() + 20_000L
        while (!isOffline() && SystemClock.elapsedRealtime() < offlineDeadline) SystemClock.sleep(50)
        check(isOffline())
        val portable = app.database.portableInventoryDao()
        fun inventoryEmpty() = runBlocking(Dispatchers.IO) {
            portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
                portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L
        }
        check(inventoryEmpty())
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)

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

        // Set the requested app locale before an Activity exists. Waiting for an
        // already-English effective locale after an AppCompat update cannot
        // prove that a pending recreation will not replace fixture content.
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        instrumentation.runOnMainSync { localeManager.applicationLocales = LocaleList.forLanguageTags(language) }
        Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language prelaunch_requested_locale=" +
            localeManager.applicationLocales.get(0)?.language)
        check(localeManager.applicationLocales.get(0)?.language == language)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val mountedHost = AtomicReference<MainActivity?>()
        val mountedLocale = AtomicReference<String?>()
        val labels = mutableMapOf<Int, String>()
        fun label(id: Int) = requireNotNull(labels[id])
        fun count(matcher: SemanticsMatcher, unmerged: Boolean = false): Int =
            compose.onAllNodes(matcher, useUnmergedTree = unmerged)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size
        fun edit(value: String) = compose.onNode(hasSetTextAction() and hasText(value))
        fun replaceText(old: String, new: String) {
            // Exact real text-field SetText semantics; not a simulated draft mutation.
            edit(old).assertIsEnabled().performSemanticsAction(SemanticsActions.SetText) { setText ->
                check(setText(AnnotatedString(new)))
            }
            compose.waitForIdle()
            edit(new).assertExists()
        }
        fun lookup() = compose.onNode(hasContentDescription(label(R.string.btn_lookup_online)) and hasClickAction())
        fun clickLookup() {
            check(isOffline())
            lookup().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { click -> check(click()) }
        }
        fun confirm() = compose.onNodeWithText(label(R.string.btn_link_sku_confirm))
        fun pending() = compose.onNodeWithText(label(R.string.msg_lookup_in_progress))

        try {
            scenario.onActivity { host ->
                Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language host_admission effective=" +
                    host.resources.configuration.locales.get(0).language + " state=${host.lifecycle.currentState}")
                check(!host.isDestroyed && host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                check(host.resources.configuration.locales.get(0).language == language)
                mountedHost.set(host)
                for (id in listOf(R.string.sheet_barcode_title, R.string.btn_lookup_online,
                    R.string.btn_link_sku_confirm, R.string.msg_lookup_in_progress,
                    R.string.msg_lookup_unavailable, R.string.msg_product_not_found,
                    R.string.msg_lookup_invalid_response)) labels[id] = host.getString(id)
                // Use real shared production sheet in the actual app-owned Activity.
                // Only the explicit transport callback and confirmation recorder are synthetic.
                host.setContent {
                    val contentLocale = LocalContext.current.resources.configuration.locales.get(0).language
                    SideEffect { mountedLocale.set(contentLocale) }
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
                                                withContext(NonCancellable) {
                                                    val result = replyA.await()
                                                    returnedA.complete(Unit)
                                                    result
                                                }
                                            }
                                        }
                                        barcodeB -> {
                                            when (requestsB.incrementAndGet()) {
                                                1 -> { check(enteredB.complete(Unit)); replyB.await() }
                                                2 -> Result.failure(RuntimeException("Synthetic HTTP 503 private detail"))
                                                3 -> {
                                                    val url = OpenFoodFactsClient.requestUrl(barcodeB)
                                                    val fake = object : java.net.HttpURLConnection(url) {
                                                        init { instanceFollowRedirects = false }
                                                        override fun connect() {}
                                                        override fun disconnect() {}
                                                        override fun usingProxy() = false
                                                        override fun getContentLengthLong() = -1L
                                                        override fun getErrorStream(): java.io.InputStream =
                                                            java.io.ByteArrayInputStream("""{"status":0,"code":"$barcodeB","status_verbose":"product not found"}""".toByteArray())
                                                    }
                                                    Result.failure(OpenFoodFactsClient.classifyHttpFailure(fake, url, barcodeB, 404))
                                                }
                                                4 -> OpenFoodFactsClient.parseProductJson(barcodeB, """{"status":1,"code":"$barcodeB","product":{"code":"$barcodeA","product_name":"$staleName","brands":"Synthetic stale brand"}}""")
                                                else -> {
                                                    unexpectedRequests.incrementAndGet()
                                                    Result.failure(IllegalStateException("Unexpected synthetic B request"))
                                                }
                                            }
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
            try {
                compose.waitUntil(20_000L) {
                    mountedLocale.get() == language &&
                        count(hasText(label(R.string.sheet_barcode_title))) == 1 &&
                        count(hasSetTextAction() and hasText(barcodeA)) == 1
                }
                scenario.onActivity { host ->
                    check(host === mountedHost.get() && !host.isDestroyed &&
                        host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        host.resources.configuration.locales.get(0).language == language)
                }
                compose.waitForIdle()
                compose.onNodeWithText(label(R.string.sheet_barcode_title)).assertExists()
                edit(barcodeA).assertExists()
            } catch (failure: Throwable) {
                // Counts only; never print full semantics trees, text content,
                // account values or snapshots. Report alternate locale as a probe,
                // never as a substitute for the exact requested localized label.
                val alternateLanguage = if (language == "en") "ar" else "en"
                val alternateTitle = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(alternateLanguage))
                }).getString(R.string.sheet_barcode_title)
                val hostProbe = runCatching {
                    var same = false
                    var actual = "unknown"
                    scenario.onActivity { host ->
                        same = host === mountedHost.get()
                        actual = host.resources.configuration.locales.get(0).language
                    }
                    "sameHost=$same hostLocale=$actual state=${scenario.state}"
                }.getOrDefault("hostProbeUnavailable")
                val structure = runCatching {
                    "roots=${count(isRoot(), true)} titleMerged=${count(hasText(label(R.string.sheet_barcode_title)))} " +
                        "titleUnmerged=${count(hasText(label(R.string.sheet_barcode_title)), true)} " +
                        "alternateTitle=${count(hasText(alternateTitle), true)} " +
                        "editableNodes=${count(hasSetTextAction(), true)} " +
                        "initialField=${count(hasSetTextAction() and hasText(barcodeA))}"
                }.getOrDefault("structureProbeUnavailable")
                Log.e("ShelfPulseBarcodeComposeQA", "barcode_compose=$language mount_failed " +
                    "requested=${localeManager.applicationLocales.get(0)?.language} " +
                    "mountedLocale=${mountedLocale.get()} $hostProbe $structure")
                throw failure
            }
            Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language exact_resumed_mount_verified")
            clickLookup()
            compose.waitUntil(10_000L) { enteredA.isCompleted }
            pending().assertExists()
            confirm().assertIsNotEnabled()
            assertFalse(confirmed.isCompleted)
            Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language first_pending_confirm_disabled")

            // Two actual semantic edits invalidate the old result without losing the manual draft.
            replaceText(initialName, manualName)
            replaceText(barcodeA, barcodeB)
            edit(manualName).assertExists()
            confirm().assertIsEnabled()
            assertFalse(confirmed.isCompleted)
            clickLookup()
            compose.waitUntil(10_000L) { enteredB.isCompleted }
            pending().assertExists()
            confirm().assertIsNotEnabled()
            edit(manualName).assertExists()
            Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language manual_edit_new_pending_verified")

            check(replyB.complete(OpenFoodFactsClient.parseProductJson(barcodeB, """{"status":1,"code":"$barcodeB","product":{"code":"$barcodeB","product_name":"$freshName","brands":"$freshBrand"}}""")))
            compose.waitUntil(10_000L) {
                compose.onAllNodes(hasSetTextAction() and hasText(freshName)).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasSetTextAction() and hasText(freshBrand)).fetchSemanticsNodes().size == 1
            }
            confirm().assertIsEnabled()
            check(replyA.complete(Result.success(ProductLookupResult(barcodeA, staleName, "Synthetic stale brand"))))
            compose.waitUntil(10_000L) { returnedA.isCompleted }
            compose.waitForIdle()
            edit(barcodeB).assertExists()
            edit(freshName).assertExists()
            edit(freshBrand).assertExists()
            edit(staleName).assertDoesNotExist()
            assertFalse(confirmed.isCompleted)
            Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language late_A_rejected_current_B_verified")
            // Accepted current-ticket failures use distinct actual localized
            // status labels; no network and no change to the last visible fields.
            for ((res, marker) in listOf(
                R.string.msg_lookup_unavailable to "accepted_503_unavailable_verified",
                R.string.msg_product_not_found to "accepted_direct_404_absence_verified",
                R.string.msg_lookup_invalid_response to "accepted_remote_identity_mismatch_invalid_verified"
            )) {
                clickLookup()
                compose.waitUntil(10_000L) { count(hasText(label(res))) == 1 }
                compose.waitForIdle()
                compose.onNodeWithText(label(res)).assertExists()
                for (other in listOf(R.string.msg_lookup_unavailable, R.string.msg_product_not_found,
                    R.string.msg_lookup_invalid_response).filter { it != res }) {
                    compose.onNodeWithText(label(other)).assertDoesNotExist()
                }
                compose.onNodeWithText("Synthetic HTTP 503 private detail", substring = true).assertDoesNotExist()
                edit(barcodeB).assertExists()
                edit(freshName).assertExists()
                edit(freshBrand).assertExists()
                edit(staleName).assertDoesNotExist()
                confirm().assertIsEnabled()
                assertFalse(confirmed.isCompleted)
                Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language $marker")
            }
            confirm().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { click -> check(click()) }
            compose.waitUntil(10_000L) { confirmed.isCompleted }
            val result = runBlocking { confirmed.await() }
            assertEquals(barcodeB, result.barcode)
            assertEquals(freshName, result.name)
            assertEquals(freshBrand, result.brand)
            assertEquals(1, requestsA.get())
            assertEquals(4, requestsB.get())
            assertEquals(0, unexpectedRequests.get())
            assertEquals(7, result.stock)
            assertEquals(1.75, result.price, 0.0)
            assertTrue(inventoryEmpty())
            check(isOffline())
            Log.i("ShelfPulseBarcodeComposeQA", "barcode_compose=$language exact_confirm_zero_inventory_writes_verified")
        } finally {
            replyA.complete(Result.failure(IllegalStateException("Synthetic fixture ended")))
            replyB.complete(Result.failure(IllegalStateException("Synthetic fixture ended")))
            scenario.close()
        }
    }
}
