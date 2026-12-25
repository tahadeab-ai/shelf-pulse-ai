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
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.SyncUncertainRecipientEntity
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.MainActivity
import com.shelfpulse.ai.ui.viewmodel.BackupPhase
import com.shelfpulse.ai.ui.viewmodel.PortableBackupViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID

/** Real offline SAF UI, exclusively in the fresh disposable cloud emulator. */
internal object PortableBackupUiFixture {
    suspend fun verify(app: ShelfPulseApplication) {
        check(app.packageName == "com.shelfpulse.ai.emulator")
        check(android.os.Build.VERSION.SDK_INT >= 33)
        check(!SyncPreferences(app).readState().config.enabled)
        val db = app.database
        val dao = db.portableInventoryDao()
        suspend fun empty() {
            check(dao.countRestoreSessions() == 0L)
            check(dao.countRestoreRecords() == 0L)
            check(dao.countRestoreCatalog() == 0L)
            check(dao.countRestoreUncertainties() == 0L)
            check(dao.countRestoreSettlements() == 0L)
        }
        empty()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val originalLocales = localeManager.applicationLocales
        try {
            for (language in listOf("en", "ar")) {
                empty()
                val locales = LocaleList.forLanguageTags(language)
                localeManager.applicationLocales = locales
                val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(locales) })
                val passphrase = "synthetic-backup-phrase-42"
                val marker = "QA portable fixture $language ${UUID.randomUUID()}"
                val filename = "shelfpulse-qa-$language-${UUID.randomUUID()}.spia"
                val id = db.inventoryDao().insertSession(InventorySessionEntity(
                    timestamp = 42, shelfLocation = marker, totalCount = 3,
                    operatorNotes = "Synthetic only", mode = "SNAP_AND_VERIFY", syncStatus = "HELD"
                ))
                check(id > 0)
                var activity: MainActivity? = null
                val protectedMarker = "$marker protected-delete"
                val ordinaryMarker = "$marker local-delete"
                var protectedPhoto: File? = null
                try {
                    fun label(resource: Int) = By.text(localized.getString(resource)).pkg(app.packageName)
                    fun await(resource: Int, timeout: Long = 12_000) {
                        check(device.wait(Until.hasObject(label(resource)), timeout)) { "Missing backup UI resource $resource ($language)" }
                    }
                    fun clickText(text: String) {
                        // The dialog body scrolls independently of History; locate
                        // the actual visible action, scrolling only if needed.
                        repeat(4) {
                            val node = device.wait(Until.findObject(By.text(text).pkg(app.packageName)), 1_000)
                            if (node != null) {
                                var action: UiObject2? = node
                                while (action != null && !action.isClickable) action = action.parent
                                if (action != null && !action.visibleBounds.isEmpty && action.isEnabled) {
                                    action.click()
                                    return
                                }
                            }
                            device.swipe(device.displayWidth / 2, device.displayHeight * 66 / 100,
                                device.displayWidth / 2, device.displayHeight * 38 / 100, 15)
                            SystemClock.sleep(200)
                        }
                        error("Backup action unavailable ($language)")
                    }
                    fun click(resource: Int) = clickText(localized.getString(resource))
                    fun dismissNotice(resource: Int) {
                        await(resource)
                        click(R.string.btn_close)
                        check(device.wait(Until.gone(label(resource)), 10_000)) {
                            "History notice did not dismiss ($language)"
                        }
                        device.waitForIdle(5_000)
                    }
                    // Deliberately force same-process Activity recreation. The
                    // manifest handles physical orientation changes separately, so
                    // this is a stronger owner-recreation check, not a rotation claim.
                    suspend fun recreateReady(phase: BackupPhase, action: Int, stagingRoot: String) {
                        val previous = requireNotNull(activity)
                        val recreated = CompletableDeferred<MainActivity>()
                        lateinit var retained: PortableBackupViewModel
                        lateinit var previousState: com.shelfpulse.ai.ui.viewmodel.BackupState
                        fun stageIdentity(): List<String> = File(app.noBackupFilesDir, stagingRoot)
                            .listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.sorted()
                        val stagingBefore = stageIdentity()
                        check(stagingBefore.size == 1) { "Expected one active private stage for $phase" }
                        val callbacks = object : Application.ActivityLifecycleCallbacks {
                            override fun onActivityCreated(a: Activity, state: Bundle?) {}
                            override fun onActivityStarted(a: Activity) {}
                            override fun onActivityResumed(a: Activity) {
                                if (a is MainActivity && a !== previous) recreated.complete(a)
                            }
                            override fun onActivityPaused(a: Activity) {}
                            override fun onActivityStopped(a: Activity) {}
                            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
                            override fun onActivityDestroyed(a: Activity) {}
                        }
                        val next = try {
                            instrumentation.runOnMainSync {
                                retained = ViewModelProvider(previous)[PortableBackupViewModel::class.java]
                                previousState = retained.state.value
                                check(previousState.phase == phase)
                                check(previousState.counts?.sessions == 1)
                                app.registerActivityLifecycleCallbacks(callbacks)
                                previous.recreate()
                            }
                            withTimeout(15_000) { recreated.await() }
                        } finally {
                            instrumentation.runOnMainSync { app.unregisterActivityLifecycleCallbacks(callbacks) }
                        }
                        activity = next
                        check(next !== previous)
                        await(action, 15_000)
                        instrumentation.runOnMainSync {
                            check(ViewModelProvider(next)[PortableBackupViewModel::class.java] === retained)
                            check(retained.state.value == previousState)
                        }
                        check(stageIdentity() == stagingBefore) { "Private stage changed during recreation" }
                        android.util.Log.i("ShelfPulseSyncQA", "backup_recreate_${language}_${phase.name}_same_owner")
                    }
                    fun passwordFields(expected: Int): List<UiObject2> {
                        val selector = By.clazz("android.widget.EditText").pkg(app.packageName)
                        check(device.wait(Until.hasObject(selector), 5_000))
                        val fields = device.findObjects(selector).sortedBy { it.visibleBounds.top }
                        check(fields.size == expected) { "Expected $expected passphrase fields; found ${fields.size}" }
                        return fields
                    }
                    fun fillPasswords(expected: Int) {
                        // Re-query after each fill: Compose may replace semantics nodes.
                        repeat(expected) { index -> passwordFields(expected)[index].text = passphrase }
                    }
                    fun pickerPackage(): String {
                        val deadline = SystemClock.uptimeMillis() + 8_000
                        while (SystemClock.uptimeMillis() < deadline) {
                            val pkg = device.currentPackageName
                            if (pkg != null && pkg.endsWith(".documentsui")) return pkg
                            SystemClock.sleep(100)
                        }
                        error("Android DocumentsUI did not open")
                    }
                    fun selectFile(pkg: String) {
                        val document = By.text(filename).pkg(pkg)
                        var item = device.wait(Until.findObject(document), 3_000)
                        if (item == null) {
                            // The system (not app) locale is English in the existing CI.
                            // OpenDocument can start at Recent while CreateDocument starts
                            // at Downloads. Navigate via the actual provider roots menu.
                            val roots = device.wait(Until.findObject(By.desc("Show roots").pkg(pkg)), 2_000)
                            if (roots != null) {
                                roots.click()
                                requireNotNull(device.wait(Until.findObject(By.text("Downloads").pkg(pkg)), 3_000)).click()
                                item = device.wait(Until.findObject(document), 4_000)
                            }
                        }
                        requireNotNull(item) { "Saved document not exposed by system picker" }.click()
                    }

                    activity = instrumentation.startActivitySync(
                        Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    ) as MainActivity
                    // This suite follows the constrained History fixtures in
                    // the integrated run. Verify the actual normal configuration,
                    // not merely the host settings commands.
                    var observedFont = 0f
                    var observedOrientation = 0
                    instrumentation.runOnMainSync {
                        val config = requireNotNull(activity).resources.configuration
                        observedFont = config.fontScale
                        observedOrientation = config.orientation
                    }
                    check(kotlin.math.abs(observedFont - 1f) < 0.01f &&
                        observedOrientation == Configuration.ORIENTATION_PORTRAIT &&
                        device.displayWidth < device.displayHeight) {
                        "Backup History requires restored portrait and font 1.0 ($language): font=$observedFont orientation=$observedOrientation display=${device.displayWidth}x${device.displayHeight}"
                    }
                    android.util.Log.i("ShelfPulseSyncQA",
                        "backup_history_config_${language}_normal_verified")
                    click(R.string.tab_history)
                    await(R.string.history_title)
                    click(R.string.backup_title)
                    // Cancel OpenDocument; no imported data or pending grant is used.
                    click(R.string.backup_open_archive)
                    pickerPackage()
                    check(device.pressBack())
                    await(R.string.backup_passphrase_hint)
                    check(dao.countRestoreSessions() == 1L)
                    fillPasswords(2)
                    click(R.string.backup_prepare_export)
                    await(R.string.backup_save_new, 25_000)
                    recreateReady(BackupPhase.EXPORT_READY, R.string.backup_save_new, "inventory_export_staging")
                    check(dao.countRestoreSessions() == 1L)
                    // CreateDocument cancellation retains the encrypted private handle.
                    click(R.string.backup_save_new)
                    pickerPackage()
                    check(device.pressBack())
                    await(R.string.backup_save_new)
                    click(R.string.backup_save_new)
                    val createPackage = pickerPackage()
                    val nameField = requireNotNull(device.wait(Until.findObject(
                        By.clazz("android.widget.EditText").pkg(createPackage)), 5_000))
                    nameField.text = filename
                    val save = device.wait(Until.findObject(By.text("Save").pkg(createPackage)), 4_000)
                        ?: device.wait(Until.findObject(By.text("SAVE").pkg(createPackage)), 2_000)
                    requireNotNull(save) { "System CreateDocument Save button missing" }.click()
                    await(R.string.backup_export_verified, 20_000)
                    click(R.string.backup_done)
                    await(R.string.backup_open_archive)

                    // Remove ONLY the explicitly seeded fixture, not arbitrary inventory.
                    val seeded = requireNotNull(db.inventoryDao().getSessionById(id))
                    check(seeded.shelfLocation == marker)
                    db.inventoryDao().deleteSession(id)
                    empty()
                    click(R.string.backup_open_archive)
                    selectFile(pickerPackage())
                    await(R.string.backup_authenticate)
                    fillPasswords(1)
                    click(R.string.backup_authenticate)
                    await(R.string.backup_confirm_restore, 25_000)
                    // Authentication and Activity recreation of the preview cannot mutate the database.
                    empty()
                    recreateReady(BackupPhase.RESTORE_READY, R.string.backup_confirm_restore, "inventory_restore_staging")
                    empty()
                    click(R.string.backup_confirm_restore)
                    await(R.string.backup_restore_complete, 20_000)
                    check(db.inventoryDao().getSessionById(id) == null) { "Archived ID was reused" }
                    val restoredId = dao.captureSessions().single { it.shelfLocation == marker }.id
                    check(restoredId > id) { "Restore did not allocate a fresh local identity" }
                    val restored = requireNotNull(db.inventoryDao().getSessionById(restoredId))
                    check(restored.shelfLocation == marker && restored.totalCount == 3)
                    check(restored.syncStatus == "HELD" && restored.syncConnectionId == null)
                    check(db.inventoryDao().getPendingSyncSessions().isEmpty())
                    check(dao.countRestoreSessions() == 1L)
                    click(R.string.backup_done)
                    await(R.string.backup_close)
                    click(R.string.backup_close)
                    await(R.string.history_title)
                    android.util.Log.i("ShelfPulseSyncQA", "backup_saf_${language}_export_restore_verified")

                    // No extra Activity or build: reuse the actual bilingual
                    // History harness and isolate exactly one row at a time.
                    fun awaitHistoryMarker(value: String) {
                        val selector = By.text(value).pkg(app.packageName)
                        repeat(8) { attempt ->
                            if (device.wait(Until.hasObject(selector), 700)) return
                            // After insertion the LazyColumn may retain the
                            // previous scroll offset. Search both directions.
                            val down = attempt < 4
                            device.swipe(device.displayWidth / 2, device.displayHeight * (if (down) 75 else 30) / 100,
                                device.displayWidth / 2, device.displayHeight * (if (down) 30 else 75) / 100, 20)
                            SystemClock.sleep(200)
                        }
                        error("History row not reachable ($language)")
                    }
                    // Final-settlement diagnostic only. The ordinary and protected
                    // deletion paths retain their original actual UI actions.
                    suspend fun confirmHistoryDeletion(finalSettledId: Long? = null) {
                        // A background semantics node may remain discoverable
                        // while a notice or dialog is animating away. Do not
                        // dispatch against an overlay from the prior action.
                        check(device.wait(Until.gone(label(R.string.sync_settle_recorded)), 10_000))
                        check(device.wait(Until.gone(label(R.string.inventory_delete_protected)), 10_000))
                        device.waitForIdle(5_000)
                        val deleteIcon = By.desc(localized.getString(R.string.history_delete_session)).pkg(app.packageName)
                        var clicked = false
                        repeat(8) {
                            if (!clicked) {
                                val icon = device.wait(Until.findObject(deleteIcon), 800)
                                if (icon != null && icon.isEnabled && !icon.visibleBounds.isEmpty) {
                                    if (finalSettledId == null) {
                                        icon.click()
                                    } else {
                                        val tag = "ShelfPulseSyncQA"
                                        val prefix = "history_delete_diag_${language}_"
                                        val beforeRow = requireNotNull(db.inventoryDao().getSessionWithUncertainty(finalSettledId))
                                        check(dao.captureSessions().single().id == finalSettledId)
                                        check(beforeRow.session.syncStatus == "HELD" && beforeRow.uncertainRecipients.isEmpty())
                                        val automation = instrumentation.uiAutomation
                                        check(android.os.Build.VERSION.SDK_INT >= 34)
                                        val cacheCleared = automation.clearCache()
                                        android.util.Log.i(tag, "${prefix}cache_refreshed=$cacheCleared")
                                        check(cacheCleared) { "Final delete hierarchy cache refresh failed ($language)" }
                                        val candidates = device.findObjects(deleteIcon).filter { it.isEnabled && !it.visibleBounds.isEmpty }
                                        android.util.Log.i(tag, "${prefix}visible_candidates=${candidates.size}")
                                        check(candidates.size == 1) { "Final delete control is not uniquely visible ($language)" }
                                        val fresh = candidates.single()
                                        val bounds = fresh.visibleBounds
                                        val x = bounds.centerX()
                                        val y = bounds.centerY()
                                        var actionable: UiObject2? = fresh
                                        while (actionable != null && !actionable.isClickable) actionable = actionable.parent
                                        val actionBounds = actionable?.visibleBounds
                                        val actionEnabled = actionable?.isEnabled == true
                                        val actionContains = actionBounds?.contains(x, y) == true
                                        val deleteDescription = localized.getString(R.string.history_delete_session)
                                        val clickableHits = device.findObjects(By.clickable(true).pkg(app.packageName)).filter {
                                            it.isEnabled && it.visibleBounds.contains(x, y)
                                        }
                                        val deleteHits = clickableHits.count { it.visibleBounds == actionBounds }
                                        val rootNode = automation.rootInActiveWindow
                                        val rootMatches = rootNode?.packageName?.toString() == app.packageName
                                        val rootWindow = rootNode?.windowId
                                        var nativeMatches = 0
                                        var nativeBounds: android.graphics.Rect? = null
                                        var nativeVisible = false
                                        var inspected = 0
                                        fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                                            try {
                                                if (depth > 40 || inspected >= 400) return
                                                inspected++
                                                if (node.packageName?.toString() == app.packageName &&
                                                    node.windowId == rootWindow &&
                                                    node.contentDescription?.toString() == deleteDescription) {
                                                    nativeMatches++
                                                    nativeBounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                                                    nativeVisible = node.isVisibleToUser
                                                }
                                                for (i in 0 until node.childCount) {
                                                    if (inspected >= 400) break
                                                    node.getChild(i)?.let { visit(it, depth + 1) }
                                                }
                                            } finally { node.recycle() }
                                        }
                                        rootNode?.let { visit(it, 0) }
                                        val untruncated = inspected < 400
                                        val exactBounds = nativeBounds == bounds
                                        val onScreen = bounds.left >= 0 && bounds.top >= 0 &&
                                            bounds.right <= device.displayWidth && bounds.bottom <= device.displayHeight
                                        fun activeState(): String {
                                            val automation = instrumentation.uiAutomation
                                            val root = automation.rootInActiveWindow
                                            val appActive = try { root?.packageName?.toString() == app.packageName }
                                            finally { root?.recycle() }
                                            val windows = automation.windows.orEmpty()
                                            val activeApp = try {
                                                windows.count { window ->
                                                    if (!window.isActive) false else {
                                                        val windowRoot = window.root
                                                        try { windowRoot?.packageName?.toString() == app.packageName }
                                                        finally { windowRoot?.recycle() }
                                                    }
                                                }
                                            } finally { windows.forEach { it.recycle() } }
                                            return "appActive=$appActive activeAppWindows=$activeApp"
                                        }
                                        val state = activeState()
                                        android.util.Log.i(tag,
                                            "${prefix}before candidates=${candidates.size} enabled=$actionEnabled clickable=${actionable?.isClickable == true} contained=$actionContains bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} center=$x,$y display=${device.displayWidth}x${device.displayHeight} clickableHits=${clickableHits.size} deleteHits=$deleteHits rootMatches=$rootMatches nativeMatches=$nativeMatches nativeVisible=$nativeVisible nativeBounds=${nativeBounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "none"} exactBounds=$exactBounds onScreen=$onScreen untruncated=$untruncated $state")
                                        check(actionEnabled && actionContains && rootMatches && nativeMatches == 1 &&
                                            nativeVisible && exactBounds && onScreen && untruncated &&
                                            clickableHits.size == 1 && deleteHits == 1 &&
                                            state.startsWith("appActive=true activeAppWindows=1")) {
                                            "Final delete control is not a verified active app target ($language)"
                                        }
                                        // One real pointer dispatch; capture its boolean
                                        // instead of UiObject2.click()'s void result.
                                        val dispatched = device.click(x, y)
                                        val appearedBeforeRefresh = device.wait(Until.hasObject(label(R.string.inventory_delete_confirmation)), 10_000)
                                        val refreshedAfter = automation.clearCache()
                                        val appeared = device.wait(Until.hasObject(label(R.string.inventory_delete_confirmation)), 2_000)
                                        val afterState = activeState()
                                        val unchanged = db.inventoryDao().getSessionWithUncertainty(finalSettledId) == beforeRow
                                        android.util.Log.i(tag,
                                            "${prefix}after dispatched=$dispatched confirmationBeforeRefresh=$appearedBeforeRefresh confirmation=$appeared cacheRefreshed=$refreshedAfter unchanged=$unchanged deleteVisible=${device.hasObject(deleteIcon)} historyVisible=${device.hasObject(label(R.string.history_title))} $afterState")
                                        check(dispatched && appeared && refreshedAfter && unchanged) {
                                            "Final delete dispatch did not produce a verified unchanged-row confirmation ($language)"
                                        }
                                    }
                                    clicked = true
                                } else {
                                    device.swipe(device.displayWidth / 2, device.displayHeight * 75 / 100,
                                        device.displayWidth / 2, device.displayHeight * 30 / 100, 20)
                                    SystemClock.sleep(200)
                                }
                            }
                        }
                        check(clicked) { "History delete icon not reachable ($language)" }
                        await(R.string.inventory_delete_confirmation)
                        // The dialog title shares the confirm label; choose
                        // only its actionable button, not the title Text.
                        val button = device.findObjects(label(R.string.history_delete_session)).mapNotNull { node ->
                            var action: UiObject2? = node
                            while (action != null && !action.isClickable) action = action.parent
                            action?.takeIf { it.isEnabled && !it.visibleBounds.isEmpty }
                        }.firstOrNull()
                        requireNotNull(button) { "History delete confirmation unavailable ($language)" }.click()
                    }

                    // Remove only our completed backup fixture before testing
                    // a separate unresolved delivery. No worker or HTTP call.
                    db.inventoryDao().deleteSession(restoredId)
                    empty()
                    val protectedId = db.inventoryDao().insertSession(InventorySessionEntity(
                        timestamp = 43, shelfLocation = protectedMarker, totalCount = 1,
                        operatorNotes = "Synthetic only", mode = "SNAP_AND_VERIFY", syncStatus = "UNCERTAIN"
                    ))
                    val candidate = File(app.filesDir, "session_photos/session_${protectedId}.jpg")
                    check(candidate.parentFile!!.isDirectory || candidate.parentFile!!.mkdir())
                    check(candidate.createNewFile())
                    protectedPhoto = candidate
                    val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.BLUE)
                        candidate.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    } finally { bitmap.recycle() }
                    val bytes = candidate.readBytes()
                    db.inventoryDao().updatePhotoPath(protectedId, candidate.absolutePath)
                    db.inventoryDao().insertUncertainRecipient(SyncUncertainRecipientEntity(
                        protectedId, "fixture-private-key", "fixture-recipient"
                    ))
                    db.inventoryDao().insertUncertainRecipient(SyncUncertainRecipientEntity(
                        protectedId, com.shelfpulse.ai.data.db.UNKNOWN_SYNC_CONNECTION, null
                    ))
                    val before = requireNotNull(db.inventoryDao().getSessionWithUncertainty(protectedId))
                    check(before.uncertainRecipients.size == 2)
                    awaitHistoryMarker(protectedMarker)
                    confirmHistoryDeletion()
                    await(R.string.inventory_delete_protected)
                    check(db.inventoryDao().getSessionWithUncertainty(protectedId) == before)
                    check(candidate.readBytes().contentEquals(bytes))
                    check(dao.countRestoreSessions() == 1L && dao.countRestoreUncertainties() == 2L)
                    dismissNotice(R.string.inventory_delete_protected)

                    // Cancel an actual confirmation, then settle exactly one
                    // recipient; protection remains for the unresolved unknown.
                    awaitHistoryMarker(protectedMarker)
                    click(R.string.sync_unresolved_history)
                    clickText(localized.getString(R.string.sync_settle_recipient, "fixture-recipient"))
                    await(R.string.sync_settle_explanation)
                    // Use the actual dialog's Cancel control; generic Back
                    // injection can fail before dispatch (and is not proof of
                    // a dismissed confirmation).
                    click(android.R.string.cancel)
                    check(device.wait(Until.gone(label(R.string.sync_settle_explanation)), 10_000)) {
                        "Settlement confirmation remained visible after Cancel ($language)"
                    }
                    device.waitForIdle(5_000)
                    check(db.inventoryDao().getSessionWithUncertainty(protectedId) == before)
                    check(candidate.readBytes().contentEquals(bytes))
                    android.util.Log.i("ShelfPulseSyncQA",
                        "history_settlement_${language}_cancelled_without_mutation")
                    click(R.string.sync_unresolved_history)
                    clickText(localized.getString(R.string.sync_settle_recipient, "fixture-recipient"))
                    click(R.string.sync_settle_confirm)
                    await(R.string.sync_settle_recorded)
                    val partial = requireNotNull(db.inventoryDao().getSessionWithUncertainty(protectedId))
                    check(partial.uncertainRecipients.single().connectionKey == com.shelfpulse.ai.data.db.UNKNOWN_SYNC_CONNECTION)
                    check(partial.settlementCount == 1L && partial.session.syncStatus == "UNCERTAIN")
                    check(candidate.readBytes().contentEquals(bytes))
                    dismissNotice(R.string.sync_settle_recorded)
                    awaitHistoryMarker(protectedMarker)
                    confirmHistoryDeletion()
                    await(R.string.inventory_delete_protected)
                    dismissNotice(R.string.inventory_delete_protected)
                    awaitHistoryMarker(protectedMarker)
                    click(R.string.sync_unresolved_history)
                    clickText(localized.getString(R.string.sync_settle_recipient,
                        localized.getString(R.string.sync_previous_recipient_unknown)))
                    await(R.string.sync_settle_unknown_warning)
                    var confirm: UiObject2? = requireNotNull(device.wait(Until.findObject(label(R.string.sync_settle_confirm)), 3_000)) {
                        "Unknown recipient confirm control missing"
                    }
                    check(!requireNotNull(confirm).visibleBounds.isEmpty)
                    while (confirm != null && !confirm.isClickable && confirm.isEnabled) confirm = confirm.parent
                    check(confirm != null && !confirm.isEnabled && !confirm.visibleBounds.isEmpty) { "Unknown recipient confirmation enabled without acknowledgement" }
                    click(R.string.sync_settle_unknown_ack)
                    click(R.string.sync_settle_confirm)
                    await(R.string.sync_settle_recorded)
                    val settled = requireNotNull(db.inventoryDao().getSessionWithUncertainty(protectedId))
                    check(settled.uncertainRecipients.isEmpty() && settled.settlementCount == 2L)
                    check(settled.session.syncStatus == "HELD" && settled.session.lastSyncedAt == null)
                    check(candidate.readBytes().contentEquals(bytes))
                    check(dao.captureSessions().single().priorDeliveryPossible)
                    check(db.inventoryDao().getPendingSyncSessions().isEmpty())
                    dismissNotice(R.string.sync_settle_recorded)
                    awaitHistoryMarker(protectedMarker)
                    android.util.Log.i("ShelfPulseSyncQA",
                        "history_settlement_${language}_notice_dismissed_before_delete")
                    confirmHistoryDeletion(protectedId)
                    val settlementDeleteDeadline = SystemClock.uptimeMillis() + 10_000
                    while ((db.inventoryDao().getSessionById(protectedId) != null || candidate.exists()) &&
                        SystemClock.uptimeMillis() < settlementDeleteDeadline) SystemClock.sleep(100)
                    check(!candidate.exists())
                    protectedPhoto = null
                    empty()
                    android.util.Log.i("ShelfPulseSyncQA", "history_settlement_${language}_confirmed_and_protected_verified")
                    val ordinaryId = db.inventoryDao().insertSession(InventorySessionEntity(
                        timestamp = 44, shelfLocation = ordinaryMarker, totalCount = 1,
                        operatorNotes = "Synthetic only", mode = "SNAP_AND_VERIFY", syncStatus = "LOCAL_ONLY"
                    ))
                    awaitHistoryMarker(ordinaryMarker)
                    confirmHistoryDeletion()
                    val deadline = SystemClock.uptimeMillis() + 10_000
                    while (db.inventoryDao().getSessionById(ordinaryId) != null && SystemClock.uptimeMillis() < deadline) {
                        SystemClock.sleep(100)
                    }
                    empty()
                    check(device.wait(Until.gone(By.text(ordinaryMarker).pkg(app.packageName)), 10_000))
                    check(!device.hasObject(label(R.string.inventory_delete_protected)))
                    android.util.Log.i("ShelfPulseSyncQA", "history_delete_${language}_protected_and_local_verified")
                } finally {
                    activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
                    // On failure do not clear the database indiscriminately.
                    dao.captureSessions().filter { it.shelfLocation in setOf(marker, protectedMarker, ordinaryMarker) }.forEach { owned ->
                        db.inventoryDao().deleteSession(owned.id)
                    }
                    protectedPhoto?.let { if (it.exists()) check(it.delete()) }
                }
                empty()
            }
        } finally {
            localeManager.applicationLocales = originalLocales
        }
    }
}
