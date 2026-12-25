package com.shelfpulse.ai.data.sync

import android.content.Context
import androidx.work.*
import com.shelfpulse.ai.ShelfPulseApplication
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.domain.model.InventorySession
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Bind every request to the immutable config that authorized its row. An old
 * row must never use a replacement connection. Do not include any raw token in a row.
 * The injected port permits fake-connector tests with no actual network calls.
 */
internal suspend fun processBoundSync(
    loadState: () -> SyncPreferenceState,
    loadRows: suspend () -> List<InventorySession>,
    claim: suspend (InventorySession, SyncBinding) -> Boolean,
    finish: suspend (InventorySession, String, Long?) -> Boolean,
    send: suspend (InventorySession, SyncConfig) -> kotlin.Result<Unit>
): Boolean = processPreparedBoundSync(loadState, loadRows, claim, finish,
    prepare = { row, _ -> kotlin.Result.success(row) }, send = send)

/**
 * QUEUED is the durable pre-I/O state. Prepare local payload/URL without
 * opening a connection, then bind the exact revision and receiver before any
 * I/O. Keep this entire admission/dispatch sequence on the I/O dispatcher;
 * there is no worker-to-transport dispatcher handoff after SENDING.
 *
 * The persisted claim precedes transport by necessity. A crash in that small
 * boundary window is still conservatively UNCERTAIN, never blindly replayed.
 */
internal suspend fun <Prepared : Any> processPreparedBoundSync(
    loadState: () -> SyncPreferenceState,
    loadRows: suspend () -> List<InventorySession>,
    claim: suspend (InventorySession, SyncBinding) -> Boolean,
    finish: suspend (InventorySession, String, Long?) -> Boolean,
    prepare: (InventorySession, SyncConfig) -> kotlin.Result<Prepared>,
    send: suspend (Prepared, SyncConfig) -> kotlin.Result<Unit>
): Boolean = withContext(kotlinx.coroutines.Dispatchers.IO) {
    var retryNeeded = false
    for (session in loadRows()) {
        val before = loadState()
        if (before.issue == SyncStorageIssue.UNAVAILABLE) {
            // A failed read is not evidence of disconnection or replacement.
            retryNeeded = true
            continue
        }
        val admission = before.binding()
        if (admission == null || session.syncConnectionId != admission.connectionId) {
            finish(session, "HELD", null)
            continue
        }
        // This port must be local-only. No transport initialization or token
        // logging: the row is still QUEUED and can be safely retired/deleted.
        val preparedResult = prepare(session, before.config)
        val failure = preparedResult.exceptionOrNull()
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (preparedResult.isFailure) {
            finish(session, "HELD", null)
            continue
        }
        val prepared = preparedResult.getOrThrow()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        // Settings may have changed during payload serialization. Reject before
        // claiming; the post-claim check below covers changes during DB CAS.
        val preclaim = loadState()
        if (preclaim.issue == SyncStorageIssue.UNAVAILABLE) {
            retryNeeded = true
            continue
        }
        if (preclaim.binding()?.connectionId != admission.connectionId) {
            finish(session, "HELD", null)
            continue
        }
        if (!claim(session, admission)) continue
        val claimed = session.copy(syncRevision = session.syncRevision + 1, syncRecipientLabel = admission.recipientLabel)
        val state = loadState()
        if (state.issue == SyncStorageIssue.UNAVAILABLE) {
            finish(claimed, "QUEUED", null)
            retryNeeded = true
            continue
        }
        if (state.binding()?.connectionId != admission.connectionId) {
            finish(claimed, "HELD", null)
            continue
        }
        // An observed cancellation before transport is a provable unsent
        // revision. A crash or cancellation during the durable claim remains
        // conservative because the caller may not observe the committed CAS.
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { finish(claimed, "QUEUED", null) }
            throw cancelled
        }
        // Secure state read is the transport admission point. Later revocation
        // cannot retract an admitted request; it never adopts replacement
        // credentials. A failed/unknown outcome is not automatically retried.
        val result = send(prepared, state.config)
        withContext(NonCancellable) {
            finish(claimed, if (result.isSuccess) "SYNCED" else "UNCERTAIN",
                if (result.isSuccess) System.currentTimeMillis() else null)
        }
    }
    retryNeeded
}

class SyncAuditWorker(appContext: Context, workerParams: WorkerParameters) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result = dispatchLock.withLock {
        val prefs = SyncPreferences(applicationContext)
        val app = applicationContext as? ShelfPulseApplication
        val repository = app?.repository ?: ShelfPulseDatabase.getInstance(applicationContext).let {
            InventoryRepository(it.inventoryDao(), it.productCatalogDao())
        }
        val connector = HttpSyncConnector()
        // The process dispatch mutex excludes another active worker. Any
        // leftover SENDING row has an unknown outcome and needs explicit review.
        repository.holdInterruptedSends()
        val retryNeeded = processPreparedBoundSync(
            loadState = prefs::readState,
            loadRows = repository::getPendingSyncSessions,
            claim = { row, binding -> repository.claimQueuedSync(row.id, binding, row.syncRevision) },
            finish = { row, status, time -> repository.finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, status, time) },
            prepare = connector::prepareSession,
            send = connector::pushPreparedSession
        )
        if (retryNeeded) Result.retry() else Result.success()
    }

    companion object {
        // Periodic and one-time workers share the same process and cannot send concurrently.
        private val dispatchLock = Mutex()
        const val WORK_NAME_ONE_TIME = "shelfpulse_sync_onetime"
        const val WORK_NAME_PERIODIC = "shelfpulse_sync_periodic"

        fun enqueueOneTimeSync(context: Context): Operation {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val work = OneTimeWorkRequestBuilder<SyncAuditWorker>().setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build()
            // Retain a serial follow-up for work queued during a send; never cancel the active write.
            return WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_ONE_TIME, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
        }

        fun enqueuePeriodicSync(context: Context): Operation {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val work = PeriodicWorkRequestBuilder<SyncAuditWorker>(15, TimeUnit.MINUTES).setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            return WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, work)
        }
    }
}
