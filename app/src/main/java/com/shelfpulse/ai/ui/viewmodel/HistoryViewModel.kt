package com.shelfpulse.ai.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.data.sync.HttpSyncConnector
import com.shelfpulse.ai.data.sync.SyncAuditWorker
import com.shelfpulse.ai.data.sync.SyncConfig
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.data.sync.SyncBinding
import com.shelfpulse.ai.domain.model.InventorySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    fun deleteSession(sessionId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val session = repository.getSessionById(sessionId)
            session?.photoPath?.let { path ->
                SessionPhotoStore.deletePhoto(path)
            }
            repository.deleteSession(sessionId)
        }
    }

    suspend fun getAnnotatedPhoto(session: InventorySession): Bitmap? = withContext(Dispatchers.IO) {
        val photoPath = session.photoPath ?: return@withContext null
        val baseBmp = SessionPhotoStore.loadPhoto(photoPath) ?: return@withContext null
        val records = repository.getRecordsForSession(session.id)
        ExportManager.createAnnotatedBitmap(baseBmp, session, records)
    }

    fun exportAndShare(
        context: Context,
        session: InventorySession,
        format: ExportFormat,
        snapshotBitmap: Bitmap? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val records = repository.getRecordsForSession(session.id)
            val uri: Uri = when (format) {
                ExportFormat.CSV -> ExportManager.exportCsv(context, session, records)
                ExportFormat.JSON -> ExportManager.exportJson(context, session, records)
                ExportFormat.ANNOTATED_IMAGE -> ExportManager.exportAnnotatedImage(context, snapshotBitmap, session, records)
                ExportFormat.PDF -> ExportManager.exportPdfReport(context, session, records, snapshotBitmap)
            }

            val mimeType = when (format) {
                ExportFormat.CSV -> "text/csv"
                ExportFormat.JSON -> "application/json"
                ExportFormat.ANNOTATED_IMAGE -> "image/jpeg"
                ExportFormat.PDF -> "application/pdf"
            }

            withContext(Dispatchers.Main) {
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "ShelfPulse Inventory Report - Session #${session.id} (${session.shelfLocation})")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Share Inventory Report"))
                } catch (e: Exception) {
                    android.util.Log.e("HistoryViewModel", "Share failed", e)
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
            val uri = ExportManager.exportAllSessionsCsv(context, currentSessions)
            withContext(Dispatchers.Main) {
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "ShelfPulse Store Summary Report - ${currentSessions.size} Sessions")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Export All Sessions CSV"))
                } catch (e: Exception) {
                    android.util.Log.e("HistoryViewModel", "Bulk CSV share failed", e)
                }
            }
        }
    }

    internal fun triggerSessionSync(context: Context, session: InventorySession, binding: SyncBinding, onResult: (Boolean) -> Unit) {
        val app = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val accepted = try {
                val current = SyncPreferences(app).readState().binding()
                val queued = current?.connectionId == binding.connectionId &&
                    repository.queueForSync(session.id, binding.connectionId)
                if (queued) SyncAuditWorker.enqueueOneTimeSync(app)
                queued
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { false }
            withContext(Dispatchers.Main) { onResult(accepted) }
        }
    }

    fun testConnection(config: SyncConfig, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val connector = HttpSyncConnector()
            val result = connector.testConnection(config)
            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    fun saveSyncConfig(context: Context, config: SyncConfig, onResult: (Result<Unit>) -> Unit) {
        val app = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val prefs = SyncPreferences(app)
            val result = try {
                val saved = prefs.saveSyncConfig(config)
                if (saved.isSuccess) {
                    val bound = prefs.readState().binding()
                    repository.holdOtherConnectionRows(bound?.connectionId)
                    if (bound != null) {
                        SyncAuditWorker.enqueuePeriodicSync(app)
                        SyncAuditWorker.enqueueOneTimeSync(app)
                    }
                }
                saved
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { Result.failure(IllegalStateException("Unable to update sync settings")) }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    fun clearSyncCredentials(context: Context, onResult: (Result<Unit>) -> Unit) =
        saveSyncConfig(context, SyncConfig(enabled = false), onResult)
}
