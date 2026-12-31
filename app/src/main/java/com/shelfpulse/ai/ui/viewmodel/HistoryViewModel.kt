package com.shelfpulse.ai.ui.viewmodel

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import com.shelfpulse.ai.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfpulse.ai.data.db.SessionDeletionOutcome
import com.shelfpulse.ai.data.export.AnnotatedShareCache
import com.shelfpulse.ai.data.export.AnnotatedShareCacheFullException
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.export.MissingProofPhotoException
import com.shelfpulse.ai.data.export.PdfNotesCapacityException
import com.shelfpulse.ai.data.export.ReportShareCacheFullException
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.data.sync.HttpSyncConnector
import com.shelfpulse.ai.data.sync.SyncAuditWorker
import com.shelfpulse.ai.data.sync.SyncConfig
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.data.sync.SyncBinding
import com.shelfpulse.ai.data.sync.SyncStorageIssue
import com.shelfpulse.ai.domain.model.InventorySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone
import java.util.concurrent.TimeUnit

internal enum class SessionSyncAdmissionOutcome { REJECTED, QUEUED, QUEUED_DISPATCH_PENDING }
internal enum class SyncSettingsOutcome { COMPLETE, FOLLOW_UP_PENDING, RECONNECT_BLOCKED }

/** The complete bulk-report boundary covers preparation and chooser launch.
 * Cancellation is not an export failure and must remain cooperative. */
internal suspend fun <T> runBulkCsvShare(
    createReport: () -> T,
    launchShare: suspend (T) -> Unit,
    onFailure: suspend () -> Unit
) = runBulkCsvShare(createReport, launchShare, onFailure, onFailure)

internal suspend fun <T> runBulkCsvShare(
    createReport: () -> T,
    launchShare: suspend (T) -> Unit,
    onFailure: suspend () -> Unit,
    onCapacityFailure: suspend () -> Unit
) = runBulkCsvShareWithFailure(createReport, launchShare, { onFailure() }, onCapacityFailure)

internal suspend fun <T> runBulkCsvShareWithFailure(
    createReport: () -> T,
    launchShare: suspend (T) -> Unit,
    onFailure: suspend (Exception) -> Unit,
    onCapacityFailure: suspend () -> Unit
) {
    try {
        val report = createReport()
        launchShare(report)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: ReportShareCacheFullException) {
        onCapacityFailure()
    } catch (failure: Exception) {
        onFailure(failure)
    }
}

/** Once dispatch was attempted, an ordinary Runtime/Binder error is not proof
 * that the receiver did not obtain the URI. Retain that exact report until TTL. */
internal fun shouldReclaimTextReportAfterFailure(dispatchAttempted: Boolean, failure: Exception): Boolean =
    failure !is kotlinx.coroutines.CancellationException &&
        (!dispatchAttempted || failure is ActivityNotFoundException || failure is SecurityException)

internal fun <T> reclaimTextReportAfterFailure(
    share: AnnotatedShareCache.Owned<T>, dispatchAttempted: Boolean, failure: Exception
) {
    if (shouldReclaimTextReportAfterFailure(dispatchAttempted, failure)) share.reclaimAfterLaunchFailure()
}

enum class ExportFormat {
    PDF,
    ANNOTATED_IMAGE,
    CSV,
    JSON
}

class HistoryViewModel(
    private val repository: InventoryRepository
) : ViewModel() {

    val sessions: StateFlow<List<InventorySession>> = repository.allSessions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun deleteSession(sessionId: Long, onResult: (SessionDeletionOutcome?) -> Unit = {}) {
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { repository.deleteSession(sessionId) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
            onResult(result)
        }
    }

    internal fun settleRecipient(reviewed: InventorySession,
        recipient: com.shelfpulse.ai.domain.model.UncertainSyncRecipient,
        confirmed: Boolean, unknownConfirmed: Boolean, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val accepted = try {
                withContext(Dispatchers.IO) {
                    repository.settleRecipient(reviewed, recipient, confirmed, unknownConfirmed)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { false }
            onResult(accepted)
        }
    }

    suspend fun getAnnotatedPhoto(session: InventorySession, zone: TimeZone = TimeZone.getDefault()): Bitmap? = withContext(Dispatchers.IO) {
        val photoPath = session.photoPath ?: return@withContext null
        val baseBmp = SessionPhotoStore.loadPhoto(photoPath) ?: return@withContext null
        val records = repository.getRecordsForSession(session.id)
        ExportManager.createAnnotatedBitmap(baseBmp, session, records, zone)
    }

    fun exportAndShare(
        context: Context,
        session: InventorySession,
        format: ExportFormat,
        snapshotBitmap: Bitmap? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            var ownedShare: AnnotatedShareCache.Owned<Uri>? = null
            val uri: Uri = try {
                val records = repository.getRecordsForSession(session.id)
                when (format) {
                    ExportFormat.CSV -> ExportManager.createCsvShare(context, session, records)
                        .also { ownedShare = it }.value
                    ExportFormat.JSON -> ExportManager.createJsonShare(context, session, records)
                        .also { ownedShare = it }.value
                    ExportFormat.ANNOTATED_IMAGE -> ExportManager.createAnnotatedImageShare(context, snapshotBitmap, session, records)
                        .also { ownedShare = it }.value
                    ExportFormat.PDF -> ExportManager.exportPdfReport(context, session, records, snapshotBitmap)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: AnnotatedShareCacheFullException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.export_annotated_cache_full), Toast.LENGTH_LONG).show()
                }
                return@launch
            } catch (_: ReportShareCacheFullException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.export_text_cache_full), Toast.LENGTH_LONG).show()
                }
                return@launch
            } catch (_: PdfNotesCapacityException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.export_pdf_notes_capacity), Toast.LENGTH_LONG).show()
                }
                return@launch
            } catch (_: MissingProofPhotoException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.export_missing_proof_photo), Toast.LENGTH_LONG).show()
                }
                return@launch
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.export_failed_generic), Toast.LENGTH_LONG).show()
                }
                return@launch
            }

            val mimeType = when (format) {
                ExportFormat.CSV -> "text/csv"
                ExportFormat.JSON -> "application/json"
                ExportFormat.ANNOTATED_IMAGE -> "image/jpeg"
                ExportFormat.PDF -> "application/pdf"
            }

            withContext(Dispatchers.Main) {
                var dispatchAttempted = false
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "ShelfPulse Inventory Report - Session #${session.id} (${session.shelfLocation})")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(shareIntent, "Share Inventory Report")
                    dispatchAttempted = true
                    context.startActivity(chooser)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ownedShare?.let { share ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            when (format) {
                                ExportFormat.CSV, ExportFormat.JSON ->
                                    reclaimTextReportAfterFailure(share, dispatchAttempted, failure)
                                // Keep the earlier annotated-image lifecycle unchanged.
                                ExportFormat.ANNOTATED_IMAGE -> share.reclaimAfterLaunchFailure()
                                ExportFormat.PDF -> Unit
                            }
                        }
                    }
                    Toast.makeText(context, context.getString(R.string.export_failed_generic), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun exportAndShareCsv(context: Context, session: InventorySession) {
        exportAndShare(context, session, ExportFormat.CSV)
    }

    fun exportAndShareAllSessionsCsv(context: Context) {
        val currentSessions = sessions.value
        if (currentSessions.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            var ownedShare: AnnotatedShareCache.Owned<Uri>? = null
            var dispatchAttempted = false
            runBulkCsvShareWithFailure(
                createReport = { ExportManager.createAllSessionsCsvShare(context, currentSessions)
                    .also { ownedShare = it }.value },
                launchShare = { uri ->
                    withContext(Dispatchers.Main) {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/csv"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, "ShelfPulse Store Summary Report - ${currentSessions.size} Sessions")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val chooser = Intent.createChooser(shareIntent, "Export All Sessions CSV")
                        dispatchAttempted = true
                        context.startActivity(chooser)
                    }
                },
                onFailure = { failure ->
                    ownedShare?.let { share ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            reclaimTextReportAfterFailure(share, dispatchAttempted, failure)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(R.string.export_failed_generic), Toast.LENGTH_LONG).show()
                    }
                },
                onCapacityFailure = {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(R.string.export_text_cache_full), Toast.LENGTH_LONG).show()
                    }
                }
            )
        }
    }

    internal fun triggerSessionSync(context: Context, session: InventorySession, binding: SyncBinding, onResult: (SessionSyncAdmissionOutcome) -> Unit) {
        val app = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val accepted = try {
                val current = SyncPreferences(app).readState().binding()
                val queued = current?.connectionId == binding.connectionId &&
                    repository.queueForSync(session, binding)
                if (!queued) SessionSyncAdmissionOutcome.REJECTED else {
                    try {
                        SyncAuditWorker.enqueueOneTimeSync(app).result.get(10, TimeUnit.SECONDS)
                        SessionSyncAdmissionOutcome.QUEUED
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { SessionSyncAdmissionOutcome.QUEUED_DISPATCH_PENDING }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { SessionSyncAdmissionOutcome.REJECTED }
            withContext(Dispatchers.Main) { onResult(accepted) }
        }
    }

    internal fun testConnection(context: Context, generation: Long, config: SyncConfig, onResult: (Result<String>) -> Unit) {
        val app = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val connector = HttpSyncConnector()
            val result = connector.testConnection(config) {
                SyncPreferences(app).admitSettingsTest(generation)
            }
            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    /** Local-only maintenance also runs when History is reopened or a delayed queue insert arrives. */
    internal suspend fun reconcileLocalQueue(context: Context) = withContext(Dispatchers.IO) {
        try { repository.reconcileRetiredQueuedRows(SyncPreferences(context.applicationContext)) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    /** Persistence and post-persistence recovery have distinct outcomes. */
    internal fun saveSyncConfig(context: Context, generation: Long, config: SyncConfig, onResult: (Result<SyncSettingsOutcome>) -> Unit) =
        updateSyncConfig(context, generation, config, explicitDisconnect = false, onResult = onResult)

    private fun updateSyncConfig(
        context: Context,
        generation: Long,
        config: SyncConfig,
        explicitDisconnect: Boolean,
        onResult: (Result<SyncSettingsOutcome>) -> Unit
    ) {
        val app = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val prefs = SyncPreferences(app)
            val saved = prefs.updateSettingsDraft(generation, config, explicitDisconnect)
            val result = if (saved.isFailure) Result.failure(checkNotNull(saved.exceptionOrNull())) else {
                val mutation = saved.getOrThrow()
                val previousConnection = mutation.previousConnection
                val bound = mutation.binding
                var followUpSucceeded = !config.enabled || bound != null
                // Old IDs are never reused. A concurrent settings update can
                // only retire this exact old connection, not new admissions.
                if (previousConnection != null && previousConnection != bound?.connectionId &&
                    (!config.enabled || mutation.issue != SyncStorageIssue.UNAVAILABLE)) {
                    try { repository.holdRetiredConnectionRows(previousConnection) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { followUpSucceeded = false }
                }
                // Even if the old secure binding was unreadable before an
                // explicit Disconnect, locally retire only proven retired queued IDs.
                if (!reconcileLocalQueue(app)) followUpSucceeded = false
                if (bound != null) {
                    try {
                        SyncAuditWorker.enqueuePeriodicSync(app).result.get(10, TimeUnit.SECONDS)
                        SyncAuditWorker.enqueueOneTimeSync(app).result.get(10, TimeUnit.SECONDS)
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { followUpSucceeded = false }
                }
                Result.success(when {
                    !config.enabled && mutation.issue == SyncStorageIssue.UNAVAILABLE -> SyncSettingsOutcome.RECONNECT_BLOCKED
                    !followUpSucceeded -> SyncSettingsOutcome.FOLLOW_UP_PENDING
                    else -> SyncSettingsOutcome.COMPLETE
                })
            }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    internal fun clearSyncCredentials(context: Context, generation: Long, onResult: (Result<SyncSettingsOutcome>) -> Unit) =
        updateSyncConfig(context, generation, SyncConfig(enabled = false), explicitDisconnect = true, onResult = onResult)

}
