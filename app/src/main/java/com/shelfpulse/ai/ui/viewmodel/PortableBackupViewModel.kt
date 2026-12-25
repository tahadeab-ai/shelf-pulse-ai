package com.shelfpulse.ai.ui.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import com.shelfpulse.ai.data.backup.*
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class BackupCounts(val sessions: Int, val records: Int, val catalog: Int, val photos: Int)
internal enum class BackupPhase { IDLE, EXPORT_PREPARING, EXPORT_READY, EXPORT_PICKER, EXPORT_WRITING, IMPORT_PICKER, IMPORT_PASSWORD, IMPORT_PREPARING, RESTORE_READY, RESTORING, CLEANING, COMPLETE }
internal enum class BackupNotice { NONE, PREPARE_FAILED, CAPACITY_LIMIT, WRITE_UNVERIFIED, WRITE_CANCELLED, IMPORT_FAILED, RESTORE_UNCERTAIN, CANCELLED, CLEANUP_WARNING, EXPORT_VERIFIED, RESTORE_COMPLETE }
internal data class BackupState(
    val phase: BackupPhase = BackupPhase.IDLE,
    val counts: BackupCounts? = null,
    val notice: BackupNotice = BackupNotice.NONE,
    val cleanupWarning: Boolean = false,
    val capacityLimit: BackupCapacityLimit? = null
)
internal interface BackupExportHandle : AutoCloseable { val counts: BackupCounts }
internal interface BackupImportHandle : AutoCloseable { val counts: BackupCounts }
internal interface BackupOperations {
    // Report preparation cleanup failure even if cancellation masks its exception.
    fun hasCleanupFailure(): Boolean = false
    suspend fun prepareExport(passphrase: CharArray): BackupExportHandle
    suspend fun writeExport(uri: Uri, handle: BackupExportHandle)
    suspend fun prepareImport(uri: Uri, passphrase: CharArray): BackupImportHandle
    suspend fun restore(handle: BackupImportHandle)
}
private class AndroidBackupOperations(context: Context, database: ShelfPulseDatabase) : BackupOperations {
    private val app = context.applicationContext
    private val docs = PortableInventoryDocuments(app)
    private val failedPreparationCleanup = java.util.concurrent.atomic.AtomicBoolean(false)
    override fun hasCleanupFailure() = failedPreparationCleanup.get()
    private val exporter = RoomPortableInventoryExport(database, app.filesDir, app.noBackupFilesDir)
    private val restorer = RoomPortableInventoryRestore(database, app.filesDir)
    private class Export(val value: PreparedEncryptedInventoryBackup) : BackupExportHandle {
        override val counts = BackupCounts(value.sessions, value.records, value.catalog, value.photos)
        override fun close() = value.close()
    }
    private class Import(val value: PreparedInventoryRestore) : BackupImportHandle {
        override val counts = with(value.snapshot) { BackupCounts(sessions.size, records.size, catalog.size, photos.size) }
        override fun close() = value.close()
    }
    override suspend fun prepareExport(passphrase: CharArray): BackupExportHandle = Export(exporter.prepare(passphrase) { failedPreparationCleanup.set(true) })
    override suspend fun writeExport(uri: Uri, handle: BackupExportHandle) = docs.writeNewDocument(uri, (handle as Export).value)
    override suspend fun prepareImport(uri: Uri, passphrase: CharArray): BackupImportHandle = Import(docs.prepareSelectedImport(uri, passphrase) { failedPreparationCleanup.set(true) })
    override suspend fun restore(handle: BackupImportHandle) {
        restorer.restoreConfirmed((handle as Import).value, confirmed = true)
    }
}

/**
 * Activity-retained owner. All entrypoints and state mutations are on Main.
 * A private scope is intentionally retired only after its actual worker drains:
 * onCleared cannot close an archive still being read or written by a provider.
 */
internal class PortableBackupViewModel(
    private val operations: BackupOperations,
    private val workerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {
    constructor(context: Context, database: ShelfPulseDatabase) : this(AndroidBackupOperations(context, database))
    private val mutable = MutableStateFlow(BackupState())
    val state = mutable.asStateFlow()
    private var running: Job? = null
    private var draining: Job? = null
    private val cleanupError = java.util.concurrent.atomic.AtomicBoolean(false)
    private var export: BackupExportHandle? = null
    private var imported: BackupImportHandle? = null
    private var input: Uri? = null
    private var retired = false
    private var cancelling = false

    // A provider may return even after cancellation. Keep its result handle
    // for cleanup, but never publish a transient ready/success state.
    private fun publish(value: BackupState) {
        if (!retired && !cancelling) {
            mutable.value = if (cleanupFailed()) {
                value.copy(cleanupWarning = true, notice = if (value.phase == BackupPhase.IDLE)
                    BackupNotice.CLEANUP_WARNING else value.notice)
            } else value
        }
    }
    private fun cleanupFailed() = cleanupError.get() || operations.hasCleanupFailure()
    private fun available(phase: BackupPhase) = !retired && mutable.value.phase == phase && running?.isCompleted != false && mutable.value.notice != BackupNotice.CLEANUP_WARNING && !cleanupFailed()

    fun prepareExport(passphrase: CharArray) {
        if (!available(BackupPhase.IDLE) || passphrase.size !in 12..256) {
            passphrase.fill('\u0000'); return
        }
        mutable.value = BackupState(BackupPhase.EXPORT_PREPARING)
        startSecret(passphrase) {
            try {
                export = operations.prepareExport(passphrase)
                publish(BackupState(BackupPhase.EXPORT_READY, export!!.counts))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (capacity: BackupCapacityException) {
                publish(BackupState(notice = BackupNotice.CAPACITY_LIMIT, capacityLimit = capacity.limit))
            }
            catch (_: Exception) { publish(BackupState(notice = BackupNotice.PREPARE_FAILED)) }
        }
    }
    fun requestExportPicker(): Boolean {
        if (!available(BackupPhase.EXPORT_READY)) return false
        mutable.value = mutable.value.copy(phase = BackupPhase.EXPORT_PICKER)
        return true
    }
    fun exportPickerResult(uri: Uri?) {
        if (!available(BackupPhase.EXPORT_PICKER)) return
        if (uri == null) { mutable.value = mutable.value.copy(phase = BackupPhase.EXPORT_READY); return }
        val handle = checkNotNull(export)
        mutable.value = mutable.value.copy(phase = BackupPhase.EXPORT_WRITING, notice = BackupNotice.NONE)
        start {
            try {
                operations.writeExport(uri, handle)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Retain ciphertext for an explicit new CreateDocument destination.
                publish(BackupState(BackupPhase.EXPORT_READY, handle.counts, BackupNotice.WRITE_UNVERIFIED))
                return@start
            }
            val clean = closeHandle(handle)
            export = null
            publish(BackupState(BackupPhase.COMPLETE, handle.counts, BackupNotice.EXPORT_VERIFIED, !clean))
        }
    }
    fun requestImportPicker(): Boolean {
        if (!available(BackupPhase.IDLE)) return false
        mutable.value = BackupState(BackupPhase.IMPORT_PICKER)
        return true
    }
    fun importPickerResult(uri: Uri?) {
        if (!available(BackupPhase.IMPORT_PICKER)) return
        input = uri
        mutable.value = BackupState(if (uri == null) BackupPhase.IDLE else BackupPhase.IMPORT_PASSWORD)
    }
    fun prepareImport(passphrase: CharArray) {
        if (!available(BackupPhase.IMPORT_PASSWORD) || passphrase.size !in 12..256) {
            passphrase.fill('\u0000'); return
        }
        val uri = checkNotNull(input)
        input = null
        mutable.value = BackupState(BackupPhase.IMPORT_PREPARING)
        startSecret(passphrase) {
            try {
                imported = operations.prepareImport(uri, passphrase)
                publish(BackupState(BackupPhase.RESTORE_READY, imported!!.counts))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { publish(BackupState(notice = BackupNotice.IMPORT_FAILED)) }
        }
    }
    fun confirmRestore() {
        if (!available(BackupPhase.RESTORE_READY)) return
        val handle = checkNotNull(imported)
        mutable.value = mutable.value.copy(phase = BackupPhase.RESTORING)
        start {
            var outcome = BackupNotice.RESTORE_COMPLETE
            try {
                operations.restore(handle)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { outcome = BackupNotice.RESTORE_UNCERTAIN }
            val clean = closeHandle(handle)
            imported = null
            publish(BackupState(BackupPhase.COMPLETE, handle.counts, outcome, !clean))
        }
    }
    /** Cancel the waiter, not the cleanup ownership. Keep admission closed
     * until the old provider/Room worker really returns and its handle closes. */
    fun cancelWork(): Boolean {
        val old = running ?: return false
        val phase = mutable.value.phase
        if (retired || cancelling || old.isCompleted || phase !in setOf(
                BackupPhase.EXPORT_PREPARING, BackupPhase.EXPORT_WRITING,
                BackupPhase.IMPORT_PREPARING, BackupPhase.RESTORING
            )) return false
        cancelling = true
        input = null
        val counts = mutable.value.counts
        mutable.value = BackupState(BackupPhase.CLEANING, counts)
        draining = old
        old.cancel()
        start {
            old.join()
            val cleanExport = closeHandle(export)
            val cleanImport = closeHandle(imported)
            export = null
            imported = null
            draining = null
            cancelling = false
            if (!retired) {
                // A cancelled external write can leave a partial document.
                // A cancelled Room call may have committed before its caller
                // observed the result. Neither outcome permits automatic retry.
                val notice = when (phase) {
                    BackupPhase.EXPORT_WRITING -> BackupNotice.WRITE_CANCELLED
                    BackupPhase.RESTORING -> BackupNotice.RESTORE_UNCERTAIN
                    else -> BackupNotice.CANCELLED
                }
                mutable.value = BackupState(BackupPhase.COMPLETE, counts, notice, cleanupFailed() || !cleanExport || !cleanImport)
            }
        }
        return true
    }

    fun discard(): Boolean {
        if (retired || running?.isCompleted == false || mutable.value.phase in setOf(BackupPhase.EXPORT_PICKER, BackupPhase.IMPORT_PICKER)) return false
        input = null
        val previousWarning = cleanupFailed() || mutable.value.cleanupWarning || mutable.value.notice == BackupNotice.CLEANUP_WARNING
        mutable.value = BackupState(BackupPhase.CLEANING)
        start {
            val cleanExport = closeHandle(export)
            val cleanImport = closeHandle(imported)
            export = null; imported = null
            mutable.value = BackupState(notice = if (!previousWarning && cleanExport && cleanImport) BackupNotice.NONE else BackupNotice.CLEANUP_WARNING)
        }
        return true
    }
    private fun start(block: suspend () -> Unit) {
        val next = workerScope.launch(start = CoroutineStart.LAZY) { block() }
        running = next
        next.start()
    }
    private fun startSecret(secret: CharArray, block: suspend () -> Unit) {
        val next = workerScope.launch(start = CoroutineStart.LAZY) {
            try { block() } finally { secret.fill('\u0000') }
        }
        next.invokeOnCompletion { secret.fill('\u0000') }
        running = next
        next.start()
    }
    private suspend fun closeHandle(handle: AutoCloseable?): Boolean =
        withContext(NonCancellable + cleanupDispatcher) {
            try { handle?.close(); true } catch (_: Exception) {
                cleanupError.set(true)
                false
            }
        }

    internal fun retire() {
        if (retired) return
        retired = true
        input = null
        val job = running
        val cancelledWorker = draining
        job?.cancel()
        cancelledWorker?.cancel()
        // Do not race a native/security/provider worker that ignores cancellation.
        workerScope.launch {
            try {
                job?.join()
                // The cancellation-cleanup job can itself have been cancelled
                // before starting; the original worker still owns resources.
                cancelledWorker?.join()
                closeHandle(export)
                closeHandle(imported)
                export = null; imported = null
            } finally { workerScope.cancel() }
        }
    }
    override fun onCleared() {
        retire()
        super.onCleared()
    }
}
