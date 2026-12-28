package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern

/** Fresh offline API35 emulator: real system picker malformed/valid rows,
 * actual localized UI recovery and no automatic inventory writes. */
@RunWith(AndroidJUnit4::class)
class GalleryImportRecoveryFixtureTest {
    @Test fun invalidThenValidGalleryImport(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "ar")
        val device = UiDevice.getInstance(instrumentation)
        val portable = app.database.portableInventoryDao()
        suspend fun emptyInventory(): Boolean = portable.countRestoreSessions() == 0L &&
            portable.countRestoreRecords() == 0L && portable.countRestoreCatalog() == 0L &&
            portable.countRestoreUncertainties() == 0L
        check(emptyInventory())
        check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null)
        check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
        check(!SyncPreferences(app).readState().config.enabled)
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun offline(): Boolean {
            return network.activeNetwork == null
        }
        suspend fun await(label: String, predicate: suspend () -> Boolean) {
            try { withTimeout(45_000) { while (true) {
                val ready = try { predicate() } catch (_: androidx.test.uiautomator.StaleObjectException) { false }
                if (ready) break
                delay(50)
            } } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(label, e) }
        }
        await("fixture offline") { offline() }
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(40f, 50f, 130f, 200f, Paint().apply { color = Color.BLUE })
            drawRect(170f, 50f, 260f, 200f, Paint().apply { color = Color.RED })
        }
        val png = ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        bitmap.recycle()
        val resolver = app.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var activity: MainActivity? = null
        var currentRow: Pair<android.net.Uri, String>? = null
        fun assertOwnedRow(row: Pair<android.net.Uri, String>) {
            requireNotNull(resolver.query(row.first, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == app.packageName && it.getString(1) == row.second && !it.moveToNext())
            }
        }
        fun createRow(suffix: String, bytes: ByteArray): Pair<android.net.Uri, String> {
            check(currentRow == null)
            val name = "shelfpulse-gallery-fixture-$language-$suffix.png"
            val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse gallery QA")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }))
            val row = uri to name
            currentRow = row
            assertOwnedRow(row)
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            assertOwnedRow(row)
            return row
        }
        try {
            // Intentionally non-image bytes, no model or user data. The actual
            // picker may suppress malformed media; absence is fixture failure,
            // not evidence that the app's import error handling failed.
            // PNG signature + IHDR is intact; IDAT/pixel stream is absent.
            // This may leave a media row with recognizable MIME/header while
            // BitmapFactory must reject its actual image data.
            val malformed = png.copyOfRange(0, 33)
            check(android.graphics.BitmapFactory.decodeByteArray(malformed, 0, malformed.size) == null)
            val bad = createRow("invalid", malformed)
            // Start in actual English. Switch only via the same real History language control
            // verified in ordinary-launch run 51989877585; never mutate application locale in test code.
            check(localeManager.applicationLocales.get(0)?.language == "en")
            instrumentation.waitForIdleSync()
            val launched = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            var readyHost: MainActivity? = null
            var lastStatus = "no check"
            fun inspectResumedHost(wantedLanguage: String): MainActivity? {
                var actual: MainActivity? = null
                var lifecycle = "none"
                var locale = "none"
                var rtl = false
                var destroyed = false
                instrumentation.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                    val candidate = resumed.singleOrNull()
                    if (candidate != null) {
                        lifecycle = candidate.lifecycle.currentState.name
                        locale = candidate.resources.configuration.locales.get(0)?.language ?: "none"
                        rtl = candidate.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
                        destroyed = candidate.isDestroyed
                        if (!destroyed && lifecycle == "RESUMED" && locale == wantedLanguage && rtl == (wantedLanguage == "ar")) actual = candidate
                    }
                }
                val packageMatches = device.currentPackageName == app.packageName
                val offlineNow = offline()
                lastStatus = "lifecycle=$lifecycle locale=$locale rtl=$rtl destroyed=$destroyed packageMatches=$packageMatches offline=$offlineNow"
                return actual.takeIf { packageMatches && offlineNow }
            }
            fun uiNode(label: String, requireClickable: Boolean): UiObject2? {
                val nodes = device.findObjects(By.text(label).pkg(app.packageName)) +
                    device.findObjects(By.desc(label).pkg(app.packageName))
                for (node in nodes.filter { it.isEnabled && !it.visibleBounds.isEmpty }) {
                    var target: UiObject2? = node
                    if (requireClickable) while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) return target
                }
                return null
            }
            suspend fun clickLabel(label: String) {
                await("actual visible clickable $label") { uiNode(label, true) != null }
                requireNotNull(uiNode(label, true)).click()
            }
            val englishHost = try {
                await("actual manual English Activity foreground") {
                    readyHost = inspectResumedHost("en"); readyHost != null
                }
                requireNotNull(readyHost)
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseGalleryQA", "SHELFPULSE_MANUAL_EN_FOREGROUND_DIAGNOSTIC " + lastStatus)
                throw failure
            }
            await("actual English manual title") { uiNode("Manual photo review • No AI", false) != null }
            val host = if (language == "ar") {
            clickLabel("History")
            await("actual English History") { uiNode("Inventory Records", false) != null }
            val enTitleX = requireNotNull(uiNode("Inventory Records", false)).visibleBounds.centerX()
            val enLangX = requireNotNull(uiNode("English", true)).visibleBounds.centerX()
            check(enTitleX < enLangX)
            clickLabel("English")
            try {
                await("Arabic History after actual UI switch") {
                    readyHost = inspectResumedHost("ar")
                    readyHost != null && uiNode("سجلات الجرد", false) != null &&
                        uiNode("العربية", true) != null
                }
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseGalleryQA", "SHELFPULSE_MANUAL_AR_FOREGROUND_DIAGNOSTIC " + lastStatus +
                    " system=${localeManager.applicationLocales.toLanguageTags()} arabicHistory=${uiNode("سجلات الجرد", false) != null}")
                throw failure
            }
            val arabicHost = requireNotNull(readyHost)
            activity = arabicHost
            check(arabicHost !== englishHost && localeManager.applicationLocales.get(0)?.language == "ar")
            val arTitleX = requireNotNull(uiNode("سجلات الجرد", false)).visibleBounds.centerX()
            val arLangX = requireNotNull(uiNode("العربية", true)).visibleBounds.centerX()
            check(arTitleX > arLangX)
            clickLabel("التقاط وتحقق")
            await("actual Arabic manual title") { uiNode("مراجعة الصورة يدوياً • بدون ذكاء اصطناعي", false) != null }
            Log.i("ShelfPulseGalleryQA", "SHELFPULSE_MANUAL_AR_LOCALIZED_RESUMED " + lastStatus)
            arabicHost
            } else englishHost
            activity = host
            fun foreground(): Boolean = inspectResumedHost(language) === host
            lateinit var vm: SnapVerifyViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(host)[SnapVerifyViewModel::class.java] }
            check(vm.manualOnly && vm.uiState.value.scanStatus == PhotoScanStatus.IDLE)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_photo_title)).pkg(app.packageName)), 30_000))
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_camera_optional)).pkg(app.packageName)), 30_000))
            check(uiNode(host.getString(R.string.manual_enable_camera), true) != null)
            check(device.findObjects(By.desc(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            check(device.findObjects(By.text(host.getString(R.string.btn_capture)).pkg(app.packageName)).isEmpty())
            fun marker(key: String) { Log.i("ShelfPulseGalleryQA", "SHELFPULSE_GALLERY_" + key + " " + language) }
            fun nativeUnmapped() = java.io.File("/proc/self/maps").useLines { lines ->
                lines.none { it.contains("lib_shelfpulse_native.so") }
            }
            check(java.io.File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
            check(nativeUnmapped())
            val beforeGeneration = vm.uiState.value.generation
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            suspend fun pickOnlyRow(label: String) {
                clickLabel(host.getString(R.string.btn_import_photo))
                await("actual system picker foreground $label") { device.currentPackageName != app.packageName }
                await("single actual system thumbnail $label") { device.findObjects(thumbnail).size == 1 }
                // One selection only; never click a different/ambiguous row.
                val node = device.findObjects(thumbnail).single()
                node.click()
            }
            pickOnlyRow("malformed")
            marker("INVALID_PICKER_TAPPED")
            await("actual localized malformed import failure") {
                foreground() && uiNode(host.getString(R.string.snap_import_failed), false) != null &&
                    uiNode(host.getString(R.string.btn_import_photo), true) != null
            }
            check(vm.pickerOutstanding.value == null)
            check(vm.uiState.value.generation == beforeGeneration &&
                vm.uiState.value.scanStatus == PhotoScanStatus.IDLE &&
                vm.uiState.value.capturedBitmap == null && emptyInventory())
            check(nativeUnmapped() && offline())
            marker("INVALID_LOCALIZED_RECOVERY_NO_SAVE")
            clickLabel(host.getString(R.string.tab_history))
            await("actual History after malformed import") { uiNode(host.getString(R.string.history_title), false) != null }
            check(emptyInventory())
            clickLabel(host.getString(R.string.tab_snap_verify))
            await("actual Snap after navigation") { foreground() && uiNode(host.getString(R.string.btn_import_photo), true) != null }
            check(vm.pickerOutstanding.value == null && emptyInventory())
            marker("NAVIGATION_RECOVERY_NO_SAVE")
            // This is the exact fixture-created, pre-verified owned URI.
            // Android can conceal owner metadata after picker access; require
            // exact name/ID/MIME/pending state and reject any foreign owner.
            // Never delete a row or choose between two picker thumbnails.
            check(currentRow == bad)
            val expectedRowId = android.content.ContentUris.parseId(bad.first)
            fun verifyExactRowForRewrite() {
                requireNotNull(resolver.query(bad.first, arrayOf(
                    MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME
                ), null, null, null)).use { cursor ->
                    check(cursor.moveToFirst()) { "Fixture-created media row unavailable" }
                    val owner = cursor.getString(4)
                    check(cursor.getLong(0) == expectedRowId && cursor.getString(1) == bad.second &&
                        cursor.getString(2) == "image/png" && cursor.getInt(3) == 0 &&
                        (owner == null || owner == app.packageName) && !cursor.moveToNext()
                    ) { "Fixture-created media identity unavailable or changed" }
                }
            }
            verifyExactRowForRewrite()
            // The platform still authorizes the write on this exact URI.
            requireNotNull(resolver.openOutputStream(bad.first, "wt")).use { it.write(png) }
            verifyExactRowForRewrite()
            val readback = requireNotNull(resolver.openInputStream(bad.first)).use { input ->
                input.readNBytes(png.size + 1)
            }
            check(readback.contentEquals(png)) { "Fixture PNG byte readback mismatch" }
            val decoded = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(readback, 0, readback.size))
            try { check(decoded.width == 320 && decoded.height == 240) } finally { decoded.recycle() }
            marker("REWRITTEN_VALID_OWNED_ROW_VERIFIED")
            pickOnlyRow("valid")
            marker("VALID_PICKER_TAPPED")
            await("actual valid manual photo after malformed import") {
                foreground() && vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW &&
                    uiNode(host.getString(R.string.btn_save_session), true) != null
            }
            val state = vm.uiState.value
            check(vm.pickerOutstanding.value == null &&
                state.capturedBitmap?.width == 320 && state.capturedBitmap?.height == 240 &&
                state.isManualReview && state.visibleCount == 0 && state.telemetry.tileCount == 0 &&
                state.telemetry.rawBoxCount == 0 && state.telemetry.mergedBoxCount == 0 &&
                state.telemetry.totalLatencyMs == 0f && emptyInventory())
            check(uiNode(host.getString(R.string.snap_import_failed), false) == null &&
                !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null && nativeUnmapped() && offline())
            marker("VALID_MANUAL_REVIEW_NO_SAVE")
            clickLabel(host.getString(R.string.tab_history))
            await("actual History after valid import") { uiNode(host.getString(R.string.history_title), false) != null }
            check(emptyInventory() && vm.uiState.value.capturedBitmap === state.capturedBitmap)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            marker("HISTORY_NO_AUTOMATIC_INVENTORY_COMPLETE")
        } finally {
            // The isolated emulator is discarded; do not delete a row unless
            // its ownership can be confirmed. No user files exist in fixture.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
