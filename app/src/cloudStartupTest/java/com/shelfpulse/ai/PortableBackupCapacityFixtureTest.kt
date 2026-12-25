package com.shelfpulse.ai

import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.backup.BackupCapacityKind
import com.shelfpulse.ai.data.backup.BackupCapacityLimit
import com.shelfpulse.ai.data.backup.PortableInventorySnapshot
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.BackupNotice
import com.shelfpulse.ai.ui.viewmodel.BackupPhase
import com.shelfpulse.ai.ui.viewmodel.PortableBackupViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

/** Real Activity, Room, backup source validation and localized UI on a fresh
 * disposable emulator. All inventory and files are synthetic; no network. */
@RunWith(AndroidJUnit4::class)
class PortableBackupCapacityFixtureTest {
    @Test fun oversizedLinkedPhotoDeniesFullBackupAndRetainsInventory(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as ShelfPulseApplication
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(!SyncPreferences(app).readState().config.enabled)
        val language = requireNotNull(InstrumentationRegistry.getArguments().getString("startupLocale"))
        check(language in setOf("en", "ar"))
        val locales = LocaleList.forLanguageTags(language)
        requireNotNull(app.getSystemService(LocaleManager::class.java)).applicationLocales = locales
        val localized = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocales(locales) }
        )
        val device = UiDevice.getInstance(instrumentation)
        val dao = app.database.inventoryDao()
        val portable = app.database.portableInventoryDao()
        check(portable.countRestoreSessions() == 0L && portable.countRestoreRecords() == 0L &&
            portable.countRestoreCatalog() == 0L)
        val id = dao.insertSession(InventorySessionEntity(timestamp = 1, shelfLocation = "Synthetic capacity fixture",
            totalCount = 2, operatorNotes = "Synthetic only", mode = "SNAP_AND_VERIFY", syncStatus = "HELD"))
        val photoDir = File(app.filesDir, "session_photos").apply { mkdirs() }
        val photo = File(photoDir, "session_$id.jpg")
        val maximum = PortableInventorySnapshot.MAX_PHOTO_BYTES
        val oversize = maximum + 1
        // Sparse synthetic data; only read endpoint sentinels for verification.
        RandomAccessFile(photo, "rw").use {
            it.setLength(oversize)
            it.seek(0); it.write(0x11)
            it.seek(oversize - 1); it.write(0x77)
        }
        dao.updatePhotoPath(id, photo.absolutePath)
        val original = requireNotNull(dao.getSessionById(id))
        val staging = File(app.noBackupFilesDir, "inventory_export_staging")
        var activity: MainActivity? = null
        try {
            fun label(resource: Int) = localized.getString(resource)
            fun text(value: String) = By.text(value).pkg(app.packageName)
            fun swipe(down: Boolean) {
                val x = device.displayWidth / 2
                val low = device.displayHeight * 65 / 100
                val high = device.displayHeight * 40 / 100
                check(device.swipe(x, if (down) low else high, x, if (down) high else low, 18))
                SystemClock.sleep(200)
            }
            fun findVisible(value: String): UiObject2 {
                repeat(12) { attempt ->
                    val node = device.wait(Until.findObject(text(value)), 500)
                    if (node != null && !node.visibleBounds.isEmpty) return node
                    // Existing dialog is scrollable. Search toward bottom,
                    // then toward top; never click an offscreen action.
                    swipe(attempt < 5)
                }
                error("Missing visible backup UI label ($language)")
            }
            fun button(resource: Int, expectedEnabled: Boolean): UiObject2 {
                val value = label(resource)
                repeat(12) { attempt ->
                    var node = device.wait(Until.findObject(text(value)), 500)
                    while (node != null) {
                        if (node.className == "android.widget.Button" || node.isClickable) {
                            if (!node.visibleBounds.isEmpty && node.isEnabled == expectedEnabled &&
                                (!expectedEnabled || node.isClickable)) return node
                            break
                        }
                        node = node.parent
                    }
                    swipe(attempt < 5)
                }
                error("Missing backup action resource=$resource enabled=$expectedEnabled ($language)")
            }
            fun click(resource: Int) = button(resource, true).click()
            fun fields(): List<UiObject2> {
                val selector = By.clazz("android.widget.EditText").pkg(app.packageName)
                repeat(8) {
                    val nodes = device.findObjects(selector).filter { !it.visibleBounds.isEmpty }.sortedBy { it.visibleBounds.top }
                    if (nodes.size == 2) return nodes
                    swipe(true)
                }
                error("Two visible password fields were not available ($language)")
            }
            fun enter(secret: String) {
                repeat(2) { index -> fields()[index].text = secret }
            }
            fun awaitState(label: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 30_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (predicate()) return
                    SystemClock.sleep(100)
                }
                error("Timeout: $label ($language)")
            }
            val running = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ) as MainActivity
            activity = running
            lateinit var owner: PortableBackupViewModel
            instrumentation.runOnMainSync { owner = ViewModelProvider(running)[PortableBackupViewModel::class.java] }
            checkNotNull(device.wait(Until.findObject(text(label(R.string.tab_history))), 15_000)).click()
            check(device.wait(Until.hasObject(text(label(R.string.history_title))), 15_000))
            click(R.string.backup_title)
            enter("synthetic-capacity-phrase")
            click(R.string.backup_prepare_export)
            awaitState("typed capacity denial") {
                val state = owner.state.value
                state.phase == BackupPhase.IDLE && state.notice == BackupNotice.CAPACITY_LIMIT
            }
            val expected = BackupCapacityLimit(BackupCapacityKind.PHOTO_BYTES, oversize, maximum)
            assertEquals(expected, owner.state.value.capacityLimit)
            assertNull(owner.state.value.counts)
            assertFalse(owner.state.value.cleanupWarning)

            findVisible(label(R.string.backup_capacity_failed))
            findVisible(localized.getString(R.string.backup_limit_photo, oversize, maximum))
            findVisible(label(R.string.backup_capacity_keep_inventory))
            check(!device.hasObject(text(label(R.string.backup_save_new))))
            check(device.currentPackageName == app.packageName)
            instrumentation.runOnMainSync { check(!owner.requestExportPicker()) }
            check(staging.listFiles().orEmpty().isEmpty())
            assertEquals(original, dao.getSessionById(id))
            assertEquals(1L, portable.countRestoreSessions())
            assertEquals(0L, portable.countRestoreRecords())
            assertEquals(0L, portable.countRestoreCatalog())
            RandomAccessFile(photo, "r").use {
                assertEquals(oversize, it.length())
                it.seek(0); assertEquals(0x11, it.read())
                it.seek(oversize - 1); assertEquals(0x77, it.read())
            }
            // Fresh IDLE fields must not retain the matching previous phrase.
            // Confirm both editable semantics and disabled actual action.
            val hints = setOf(label(R.string.backup_passphrase), label(R.string.backup_repeat_passphrase))
            check(fields().all { it.text.isNullOrEmpty() || it.text in hints })
            check(!button(R.string.backup_prepare_export, false).isEnabled)
            // A new explicit attempt remains available; no repeated export
            // of the known invalid inventory is performed by this fixture.
            enter("synthetic-capacity-retry")
            check(button(R.string.backup_prepare_export, true).isEnabled)
            check(owner.state.value.phase == BackupPhase.IDLE)
            check(staging.listFiles().orEmpty().isEmpty())
            check(dao.getSessionById(id) == original)
            Log.i("ShelfPulseCapacityQA", "capacity=$language actual_room_photo_denial_localized_retry_no_archive_verified")
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
            // The workflow resets the entire disposable application between
            // languages. Leave fixture inventory untouched as proof of denial.
        }
        Unit
    }
}
