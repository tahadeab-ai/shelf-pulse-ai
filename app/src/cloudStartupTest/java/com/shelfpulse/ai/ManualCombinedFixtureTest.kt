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
import android.net.NetworkCapabilities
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
import com.shelfpulse.ai.data.backup.PortableInventoryImport
import com.shelfpulse.ai.data.backup.RoomPortableInventoryExport
import com.shelfpulse.ai.data.backup.RoomPortableInventoryRestore
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.regex.Pattern

/** Disposable actual emulator: denied CAMERA, real picker, manual Activity state, explicit UI save.
 * Marker commands use the real Activity ViewModel; physical touchscreen/handset is not asserted. */
@RunWith(AndroidJUnit4::class)
class ManualCombinedFixtureTest {
    @Test fun manualBackupExportWithCameraDenied(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureLocale"))
        check(language == "ar" || language == "en")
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
            val active = network.activeNetwork ?: return true
            return network.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true
        }
        suspend fun await(label: String, predicate: suspend () -> Boolean) {
            try { withTimeout(45_000) { while (!predicate()) delay(50) } }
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
        val name = "shelfpulse-manual-fixture-${language}.png"
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShelfPulse manual QA")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }))
        var activity: MainActivity? = null
        fun assertOwnedRow() {
            requireNotNull(resolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == app.packageName && it.getString(1) == name && !it.moveToNext())
            }
        }
        try {
            assertOwnedRow()
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(png) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            assertOwnedRow()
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
                await("actual click $label") {
                    val target = uiNode(label, true)
                    if (target == null) false else { target.click(); true }
                }
            }
            val englishHost = try {
                await("actual manual English Activity foreground") {
                    readyHost = inspectResumedHost("en"); readyHost != null
                }
                requireNotNull(readyHost)
            } catch (failure: AssertionError) {
                Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_EN_FOREGROUND_DIAGNOSTIC " + lastStatus)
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
                Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_AR_FOREGROUND_DIAGNOSTIC " + lastStatus +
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
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_AR_LOCALIZED_RESUMED " + lastStatus)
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
            // The system Photo Picker is available as a text button, not a camera control.
            clickLabel(host.getString(R.string.btn_import_photo))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_PICKER_REACHED " + language)
            val thumbnail = By.res(Pattern.compile("com(\\.google)?\\.android\\.providers\\.media(\\.module)?:id/icon_thumbnail"))
            check(device.wait(Until.hasObject(thumbnail), 30_000))
            val images = device.findObjects(thumbnail)
            check(images.size == 1)
            images.single().click()
            await("actual picker manual review") { foreground() && vm.uiState.value.scanStatus == PhotoScanStatus.MANUAL_REVIEW }
            val state = vm.uiState.value
            check(state.capturedBitmap?.width == 320 && state.capturedBitmap?.height == 240)
            check(state.isManualReview && state.visibleCount == 0 && state.telemetry.tileCount == 0 &&
                state.telemetry.rawBoxCount == 0 && state.telemetry.mergedBoxCount == 0 && state.telemetry.totalLatencyMs == 0f)
            check(!app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null && emptyInventory())
            // Zero manual markers are never an automatic result; require explicit dialog confirmation.
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            // Barcode form remains usable but does not offer an enabled camera scanner.
            clickLabel(host.getString(R.string.btn_link_barcode_sku))
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.sheet_barcode_title)).pkg(app.packageName)), 30_000))
            check(device.wait(Until.hasObject(By.clazz("android.widget.EditText").pkg(app.packageName)), 30_000))
            // Disabled Compose controls may be omitted from the accessibility tree; assert no enabled scanner instead.
            check(uiNode(host.getString(R.string.btn_toggle_camera), true) == null)
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            device.pressBack()
            await("manual confirm dialog after SKU dismissal") { uiNode(host.getString(R.string.manual_confirm_title), false) != null }
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_cancel)).pkg(app.packageName)), 30_000)).click()
            check(emptyInventory() && vm.uiState.value.visibleCount == 0)
            instrumentation.runOnMainSync {
                val stale = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                try { check(!vm.processImportedBitmap(stale, state.generation - 1)) } finally { stale.recycle() }
                check(vm.uiState.value.capturedBitmap === state.capturedBitmap)
                vm.setScanMode(ScanMode.SAHI_2X2)
                check(vm.uiState.value.scanMode == ScanMode.SINGLE_640)
                vm.addManualMarker(0.25f, 0.5f)
                vm.addManualMarker(0.65f, 0.5f)
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 1)
                vm.toggleBoxExclusion(0)
                check(vm.uiState.value.visibleCount == 2)
            }
            check(vm.uiState.value.detections.all { it.isManualMarker && it.score == 0f })
            val label = requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.manual_products_marked)).pkg(app.packageName)), 30_000))
            check(label.parent?.findObject(By.text(Pattern.compile("[0-9]+"))) != null)
            check(label.parent?.findObject(By.text("2")) != null)
            check(emptyInventory())
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_PICKER_AND_MARKERS " + language)
            // The isolated atomic-evidence fixture already verifies rollback faults.
            // Here continue the real saved row into backup and report export on the combined source.
            val photoDir = File(app.filesDir, "session_photos")
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save_session)).pkg(app.packageName)), 30_000)).click()
            check(device.wait(Until.hasObject(By.text(host.getString(R.string.manual_confirm_title)).pkg(app.packageName)), 30_000))
            check(emptyInventory())
            requireNotNull(device.wait(Until.findObject(By.text(host.getString(R.string.btn_save)).pkg(app.packageName)), 30_000)).click()
            await("explicit save and photo settled") {
                vm.savingDrafts.value.isEmpty() && portable.countRestoreSessions() == 1L && portable.countRestoreRecords() == 2L
            }
            val dao = app.database.inventoryDao()
            val row = dao.getAllSessions().first().single()
            val id = row.id
            val session = requireNotNull(app.repository.getSessionById(id))
            val records = app.repository.getRecordsForSession(id)
            check(session.mode == MANUAL_SNAP_MODE && session.totalCount == 2 && session.rawBoxCount == 0 &&
                session.mergedBoxCount == 0 && session.tileCount == 0 && session.syncStatus == "LOCAL_ONLY" &&
                session.syncConnectionId == null && records.size == 2 && records.all { it.isManual && it.confidence == 0f })
            check(requireNotNull(session.photoPath).let { File(it).isFile && File(it).length() > 0L })
            val evidence = requireNotNull(android.graphics.BitmapFactory.decodeFile(session.photoPath))
            try { check(evidence.width == 320 && evidence.height == 240) } finally { evidence.recycle() }
            check(photoDir.listFiles()?.map { it.name } == listOf("session_${id}.jpg"))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_EVIDENCE_LINKED_ONCE " + language)
            check(app.repository.getPendingSyncSessions().isEmpty())
            val json = JSONObject(ExportManager.generateJsonString(session, records))
            check(json.getJSONObject("session").getString("mode") == MANUAL_SNAP_MODE)
            check(json.getJSONObject("metrics").getInt("autoCount") == 0 && json.getJSONObject("metrics").isNull("avgConfidence"))
            check(ExportManager.generateCsvString(session, records).contains(MANUAL_SNAP_MODE))
            check(ExportManager.generateAllSessionsCsvString(listOf(session)).contains(MANUAL_SNAP_MODE))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_DB_EXPORT " + language)
            val photoFile = File(requireNotNull(session.photoPath))
            val originalPhoto = photoFile.readBytes()
            val passphrase = "Synthetic integrated backup fixture".toCharArray()
            try {
                val encrypted = RoomPortableInventoryExport(app.database, app.filesDir, app.noBackupFilesDir)
                    .prepare(passphrase).use { backup ->
                        check(backup.sessions == 1 && backup.records == 2 && backup.photos == 1 && backup.catalog == 0)
                        ByteArrayOutputStream().use { output ->
                            backup.copyTo(output)
                            output.toByteArray().also { check(it.size.toLong() == backup.sizeBytes) }
                        }
                    }
                check(java.nio.ByteBuffer.wrap(encrypted).getInt(4) == 1)
                PortableInventoryImport.prepare(app, ByteArrayInputStream(encrypted), passphrase).use { imported ->
                    val snapshot = imported.snapshot
                    check(snapshot.version == 2 && snapshot.sessions.single().mode == MANUAL_SNAP_MODE)
                    check(snapshot.sessions.single().id == id && snapshot.sessions.single().totalCount == 2 &&
                        !snapshot.sessions.single().priorDeliveryPossible)
                    check(snapshot.records.size == 2 && snapshot.records.all { it.sessionId == id && it.isManual && it.confidence == 0f })
                    check(snapshot.photos.single().sessionId == id &&
                        snapshot.photos.single().byteCount == originalPhoto.size.toLong())
                    check(imported.openPhoto(id).use { it.readBytes() }.contentEquals(originalPhoto))
                    check(snapshot.sessions.single().freshRestoreInsert().let {
                        it.syncStatus == "HELD" && it.syncConnectionId == null && it.syncRecipientLabel == null
                    })
                    try {
                        RoomPortableInventoryRestore(app.database, app.filesDir).restoreConfirmed(imported, true)
                        error("Occupied inventory restore unexpectedly succeeded")
                    } catch (failure: IllegalStateException) {
                        check(failure.message == "Restore requires an empty inventory and catalog")
                    }
                }
            } finally { passphrase.fill('\u0000') }
            check(portable.countRestoreSessions() == 1L && portable.countRestoreRecords() == 2L &&
                portable.countRestoreCatalog() == 0L && portable.countRestoreUncertainties() == 0L)
            check(app.repository.getSessionById(id) == session && photoFile.readBytes().contentEquals(originalPhoto))
            check(photoDir.listFiles()?.map { it.name } == listOf("session_${id}.jpg"))
            check(app.repository.getPendingSyncSessions().isEmpty())
            Log.i("ShelfPulseManualQA", "SHELFPULSE_COMBINED_MANUAL_BACKUP_V2 " + language)

            val jpeg = ExportManager.exportAnnotatedImage(app, null, session, records)
            check(resolver.getType(jpeg) == "image/jpeg")
            val proof = requireNotNull(resolver.openInputStream(jpeg)).use {
                requireNotNull(android.graphics.BitmapFactory.decodeStream(it))
            }
            try { check(proof.width == 320 && proof.height == 240) } finally { proof.recycle() }
            val pdf = ExportManager.exportPdfReport(app, session, records)
            check(resolver.getType(pdf) == "application/pdf")
            android.graphics.pdf.PdfRenderer(requireNotNull(resolver.openFileDescriptor(pdf, "r"))).use {
                check(it.pageCount == 1)
                // API35 English text extraction is independently verified.
                // Arabic renderer bidi extraction is not claimed here.
                if (language == "en") it.openPage(0).use { page ->
                    check(!page.textContents.joinToString(" ") { content -> content.text }.contains("PHOTO EVIDENCE NOT AVAILABLE"))
                }
            }
            val missing = session.copy(photoPath = null)
            try {
                ExportManager.exportAnnotatedImage(app, null, missing, records)
                error("Missing evidence substituted a JPEG")
            } catch (_: com.shelfpulse.ai.data.export.MissingProofPhotoException) { }
            val missingPdf = ExportManager.exportPdfReport(app, session.copy(id = id + 1, photoPath = null), records)
            android.graphics.pdf.PdfRenderer(requireNotNull(resolver.openFileDescriptor(missingPdf, "r"))).use {
                check(it.pageCount == 1)
                if (language == "en") it.openPage(0).use { page ->
                    check(page.textContents.joinToString(" ") { content -> content.text }.contains("PHOTO EVIDENCE NOT AVAILABLE"))
                }
            }
            Log.i("ShelfPulseManualQA", "SHELFPULSE_COMBINED_MANUAL_REPORTS " + language)

            // Proven gallery selector: Compose navigation may expose text rather than content-description.
            fun nodes(id: Int): List<UiObject2> = device.findObjects(By.text(host.getString(id)).pkg(app.packageName)) +
                device.findObjects(By.desc(host.getString(id)).pkg(app.packageName))
            fun visible(id: Int) = nodes(id).any { !it.visibleBounds.isEmpty }
            fun clickNavigation(id: Int): Boolean {
                for (node in nodes(id).filter { !it.visibleBounds.isEmpty && it.isEnabled }) {
                    var target: UiObject2? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null && target.isEnabled && !target.visibleBounds.isEmpty) {
                        target.click()
                        return true
                    }
                }
                return false
            }
            await("actual History navigation selector") { clickNavigation(R.string.tab_history) }
            await("actual History route") { visible(R.string.history_title) }
            repeat(8) {
                if (!visible(R.string.manual_history_label)) {
                    val x = device.displayWidth / 2
                    device.swipe(x, device.displayHeight * 66 / 100, x, device.displayHeight * 38 / 100, 18)
                    delay(200)
                }
            }
            check(visible(R.string.manual_history_label))
            Log.i("ShelfPulseManualQA", "SHELFPULSE_MANUAL_ACTUAL_EXPLICIT_LOCAL_SAVE_HISTORY_EXPORT " + language)
            check(!app.nativeEngine.modelReady.value && offline())
            check(app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            Log.i("ShelfPulseManualQA", "SHELFPULSE_CAMERA_DENIED_MANUAL_SAVE_VERIFIED " + language)
        } finally {
            // The CI matrix creates a fresh disposable emulator per language and destroys it.
            // Android may conceal the row owner after Photo Picker access; never delete an
            // unverifiable media row. This fixture contains only the generated synthetic image.
            instrumentation.runOnMainSync { activity?.finish() }
        }
    }
}
