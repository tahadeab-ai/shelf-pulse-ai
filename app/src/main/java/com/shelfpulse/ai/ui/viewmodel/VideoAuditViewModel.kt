package com.shelfpulse.ai.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.repository.processCatalogWriteFence
import com.shelfpulse.ai.data.repository.processInventorySnapshotFence
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import com.shelfpulse.ai.domain.model.Telemetry
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.nativebridge.VideoLeaseAdmission
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

enum class VideoAuditStatus { IDLE, LOADING, RUNNING, COMPLETE, PARTIAL, FAILED, CANCELLED }

private const val VIDEO_SAMPLE_INTERVAL_MS = 250L

internal fun scheduledVideoSamples(durationMs: Long): Int {
    if (durationMs <= 0L) return 0
    val samples = (durationMs - 1L) / VIDEO_SAMPLE_INTERVAL_MS + 1L
    return if (samples <= Int.MAX_VALUE.toLong()) samples.toInt() else 0
}

internal fun videoAuditFailureStatus(processed: Int): VideoAuditStatus =
    if (processed > 0) VideoAuditStatus.PARTIAL else VideoAuditStatus.FAILED

data class VideoAuditUiState(
    val videoUri: Uri? = null,
    val videoDurationMs: Long = 0L,
    val totalFrames: Int = 0,
    val currentFrame: Int = 0,
    val auditStatus: VideoAuditStatus = VideoAuditStatus.IDLE,
    internal val generation: Long = 0L,
    internal val verifiedRecords: List<ShelfScanRecord> = emptyList(),
    val currentPreviewBitmap: Bitmap? = null,
    val currentDetections: List<DetectionResult> = emptyList(),
    val uniqueTrackedCount: Int = 0,
    val telemetry: Telemetry = Telemetry(),
    val isSaved: Boolean = false,
    val lastSavedSessionId: Long? = null,
    val committedEarlierSnapshot: Boolean = false,
    val saveFailed: Boolean = false,
    val confThresh: Float = 0.30f,
    val nmsThresh: Float = 0.45f,
    val targetResolution: Int = 640,
    val depthMultiplier: Int = 1,
    val linkedBarcode: String? = null,
    val linkedProductName: String? = null,
    val linkedBrand: String? = null,
    val linkedExpectedStock: Int? = null,
    val linkedUnitPrice: Double? = null
) {
    val isAuditing: Boolean get() = auditStatus == VideoAuditStatus.RUNNING
    val canStart: Boolean get() = videoUri != null && totalFrames > 0 && !isAuditing
    val canSave: Boolean get() = auditStatus == VideoAuditStatus.COMPLETE && totalFrames > 0 && currentFrame == totalFrames

    val canCommitReview: Boolean get() = canSave && lastSavedSessionId == null

    val frontFacings: Int
        get() = uniqueTrackedCount

    val totalCountWithDepth: Int
        get() = frontFacings * depthMultiplier.coerceIn(1, 20)

    val variance: Int?
        get() = linkedExpectedStock?.takeIf { canSave }?.let { totalCountWithDepth - it }

    val totalFinancialValue: Double?
        get() = linkedUnitPrice?.takeIf { canSave }?.let { totalCountWithDepth * it }
}

class VideoAuditViewModel(
    private val nativeEngine: ShelfPulseNativeEngine,
    private val repository: InventoryRepository
) : ViewModel() {

    companion object {
        private const val TAG = "VideoAuditViewModel"
    }

    private val _uiState = MutableStateFlow(VideoAuditUiState())
    val uiState: StateFlow<VideoAuditUiState> = _uiState.asStateFlow()

    private var auditJob: Job? = null
    private val pendingTrackerClaim = AtomicReference<VideoLeaseAdmission?>(null)
    private var metadataJob: Job? = null
    private val _savingDrafts = MutableStateFlow<Set<Long>>(emptySet())
    val savingDrafts: StateFlow<Set<Long>> = _savingDrafts.asStateFlow()

    internal fun captureModelEpoch(): Long? = nativeEngine.detectorEpoch()
    private val pickerAdmission = PickerAdmission()

    @MainThread
    internal fun beginPicker(): Boolean = pickerAdmission.begin(captureModelEpoch(), _uiState.value.generation)

    @MainThread
    internal fun consumePicker(): Long? = pickerAdmission.consume(captureModelEpoch(), _uiState.value.generation)

    @MainThread
    internal fun cancelPicker() = pickerAdmission.cancel()
    // A cancelled native inference can finish later. Serialize video runs so an old
    // frame cannot enter the shared native tracker after the new run resets it.
    private val auditMutex = Mutex()

    private inline fun updateRun(generation: Long, transform: (VideoAuditUiState) -> VideoAuditUiState) {
        _uiState.update { state -> if (state.generation == generation) transform(state) else state }
    }

    @MainThread
    fun setVideoUri(context: Context, uri: Uri, epoch: Long? = captureModelEpoch()) {
        nativeEngine.admitForDetectorEpoch(epoch) {
            cancelAudit()
            metadataJob?.cancel()
            val selection = _uiState.value.generation + 1
            _uiState.update {
                VideoAuditUiState(
                    videoUri = uri,
                    auditStatus = VideoAuditStatus.LOADING,
                    generation = selection,
                    confThresh = it.confThresh,
                    nmsThresh = it.nmsThresh
                )
            }
            metadataJob = viewModelScope.launch {
                try {
                    val durationMs = withContext(Dispatchers.IO) {
                        withVideo(context, uri) {
                            it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        }
                    }
                    val frames = scheduledVideoSamples(durationMs)
                    updateRun(selection) {
                        it.copy(videoDurationMs = durationMs, totalFrames = frames,
                            auditStatus = if (frames > 0) VideoAuditStatus.IDLE else VideoAuditStatus.FAILED)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Log.w(TAG, "Unable to read video metadata")
                    updateRun(selection) { it.copy(auditStatus = VideoAuditStatus.FAILED) }
                }
            }
        }
    }

    fun startAudit(context: Context) {
        val previous = _uiState.value
        val uri = previous.videoUri ?: return
        if (!previous.canStart || previous.canSave) return
        val detector = nativeEngine.detectorEpoch() ?: return
        val generation = previous.generation + 1
        val trackerAdmission = VideoLeaseAdmission()
        retireAdmission(pendingTrackerClaim.getAndSet(trackerAdmission))
        _uiState.update {
            it.copy(
                generation = generation, auditStatus = VideoAuditStatus.RUNNING,
                currentFrame = 0, uniqueTrackedCount = 0, verifiedRecords = emptyList(),
                currentPreviewBitmap = null, currentDetections = emptyList(), telemetry = Telemetry(),
                isSaved = false, lastSavedSessionId = null,
                committedEarlierSnapshot = false, saveFailed = false
            )
        }
        auditJob = viewModelScope.launch(Dispatchers.Default) {
            var processed = 0
            var leasedEpoch: Long? = null
            val records = linkedMapOf<Int, ShelfScanRecord>()
            try {
                auditMutex.withLock {
                    ensureActive()
                    if (_uiState.value.generation != generation) return@withLock
                    val runScope = this
                    val epoch = nativeEngine.claimVideoTracker(detector) {
                        val current = _uiState.value
                        runScope.isActive && current.generation == generation && current.isAuditing && trackerAdmission.tryClaim()
                    }
                    if (epoch == null) {
                        updateRun(generation) { it.copy(auditStatus = VideoAuditStatus.FAILED) }
                        return@withLock
                    }
                    leasedEpoch = epoch
                    if (!trackerAdmission.publish(epoch)) {
                        nativeEngine.retireVideoTracker(epoch)
                        return@withLock
                    }
                    ensureActive()
                    withVideo(context, uri) { retriever ->
                        for (index in 0 until previous.totalFrames) {
                            ensureActive()
                            val timeUs = index * VIDEO_SAMPLE_INTERVAL_MS * 1000L
                            val frame = readFrame(retriever, timeUs, previous.targetResolution) ?: break
                            val output = try {
                                ensureActive()
                                nativeEngine.runForModelEpoch(epoch) {
                                    // A cancelled worker may win the native monitor before
                                    // asynchronous epoch retirement. Recheck immediately
                                    // before JNI; active() is the claim's start boundary.
                                    val state = _uiState.value
                                    if (!runScope.isActive || state.generation != generation ||
                                        !state.isAuditing || !trackerAdmission.active(epoch)) {
                                        return@runForModelEpoch null
                                    }
                                    nativeEngine.detectBitmapOrNull(
                                        bitmap = frame,
                                        confThresh = previous.confThresh,
                                        nmsThresh = previous.nmsThresh,
                                        enableTracking = true,
                                        targetSize = previous.targetResolution
                                    )
                                }.also { ensureActive() }
                            } catch (e: Exception) {
                                frame.recycle()
                                throw e
                            } catch (e: LinkageError) {
                                frame.recycle()
                                throw e
                            }
                            if (output == null) {
                                frame.recycle()
                                break
                            }
                            val (detections, telemetry) = output
                            for (d in detections) {
                                if (d.trackId > 0 && d.trackId !in records) {
                                    records[d.trackId] = ShelfScanRecord(
                                        sessionId = 0, x1 = d.x1, y1 = d.y1, x2 = d.x2, y2 = d.y2,
                                        confidence = d.score, classId = d.classId, trackId = d.trackId
                                    )
                                }
                            }
                            processed++
                            updateRun(generation) {
                                it.copy(currentFrame = processed, currentPreviewBitmap = frame,
                                    currentDetections = detections, uniqueTrackedCount = records.size, telemetry = telemetry)
                            }
                        }
                    }
                }
                ensureActive()
                updateRun(generation) {
                    val complete = processed == previous.totalFrames
                    it.copy(
                        auditStatus = if (complete) VideoAuditStatus.COMPLETE else videoAuditFailureStatus(processed),
                        verifiedRecords = if (complete) records.values.toList() else emptyList()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "Video audit could not process all scheduled samples")
                updateRun(generation) { it.copy(auditStatus = videoAuditFailureStatus(processed)) }
            } catch (_: LinkageError) {
                Log.w(TAG, "Native video inference unavailable")
                updateRun(generation) { it.copy(auditStatus = videoAuditFailureStatus(processed)) }
            } finally {
                val cancelled = trackerAdmission.finish()
                leasedEpoch?.let { epoch ->
                    if (cancelled) nativeEngine.retireVideoTracker(epoch)
                    else nativeEngine.releaseVideoTracker(epoch)
                }
                pendingTrackerClaim.compareAndSet(trackerAdmission, null)
            }
        }
    }

    private inline fun <T> withVideo(context: Context, uri: Uri, block: (MediaMetadataRetriever) -> T): T {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            return block(retriever)
        } finally {
            retriever.release()
        }
    }

    private fun readFrame(retriever: MediaMetadataRetriever, timeUs: Long, size: Int): Bitmap? {
        val scaled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, size, size)
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }
        val raw = scaled ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
        val software = if (raw.config == Bitmap.Config.ARGB_8888) raw else {
            try {
                raw.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                raw.recycle()
            } ?: return null
        }
        if (software.width <= size && software.height <= size) return software
        val factor = size.toFloat() / maxOf(software.width, software.height)
        return try {
            Bitmap.createScaledBitmap(
                software, (software.width * factor).toInt().coerceAtLeast(1),
                (software.height * factor).toInt().coerceAtLeast(1), true
            ).also { if (it !== software) software.recycle() }
        } catch (e: RuntimeException) {
            software.recycle()
            throw e
        }
    }

    private fun retireAdmission(admission: VideoLeaseAdmission?) {
        val epoch = admission?.cancel() ?: return
        // Independent of the blocked media worker and of ViewModel teardown.
        val engine = nativeEngine
        CoroutineScope(Dispatchers.Default).launch { engine.retireVideoTracker(epoch) }
    }

    fun cancelAudit() {
        retireAdmission(pendingTrackerClaim.getAndSet(null))
        _uiState.update {
            if (it.isAuditing) it.copy(auditStatus = VideoAuditStatus.CANCELLED, generation = it.generation + 1)
            else it
        }
        auditJob?.cancel()
    }

    override fun onCleared() {
        retireAdmission(pendingTrackerClaim.getAndSet(null))
        auditJob?.cancel()
        super.onCleared()
    }

    internal fun invalidateRunningAudit() {
        if (_uiState.value.isAuditing) cancelAudit()
    }

    internal suspend fun awaitRetiredAudit() {
        auditJob?.join()
    }

    fun setDepthMultiplier(depth: Int) {
        _uiState.update { it.copy(depthMultiplier = depth.coerceIn(1, 20)) }
    }

    fun linkSku(
        barcode: String,
        productName: String,
        brand: String?,
        expectedStock: Int?,
        unitPrice: Double?
    ) {
        _uiState.update {
            it.copy(
                linkedBarcode = barcode,
                linkedProductName = productName,
                linkedBrand = brand,
                linkedExpectedStock = expectedStock,
                linkedUnitPrice = unitPrice
            )
        }
    }

    fun clearLinkedProduct() {
        _uiState.update {
            it.copy(
                linkedBarcode = null,
                linkedProductName = null,
                linkedBrand = null,
                linkedExpectedStock = null,
                linkedUnitPrice = null
            )
        }
    }

    @MainThread
    fun saveSession(
        shelfLocation: String,
        notes: String,
        initialSyncStatus: String = "LOCAL_ONLY",
        context: Context? = null,
        syncConnectionId: String? = null,
        syncRecipientLabel: String? = null,
        onComplete: (Long) -> Unit = {}
    ): Boolean {
        val captured = _uiState.value
        if (!captured.canCommitReview || captured.generation in _savingDrafts.value) return false
        val state = captured.copy(saveFailed = false)
        val confirmation = processCatalogWriteFence.confirm()
        _savingDrafts.update { it + state.generation }
        _uiState.update { if (it.generation == state.generation) it.copy(saveFailed = false) else it }
        val appContext = context?.applicationContext
        val records = state.verifiedRecords
        val uniqueCount = state.uniqueTrackedCount
        val bestFrame = state.currentPreviewBitmap

        viewModelScope.launch {
            try {
                // Once a save is confirmed, finish local persistence and its
                // notification together even if the Activity owner is cleared.
                withContext(NonCancellable) {
                    val sessionId = try {
                        withContext(Dispatchers.IO) {
                            val depth = state.depthMultiplier.coerceIn(1, 20)
                            val totalCount = state.totalCountWithDepth

                            val session = InventorySession(
                                shelfLocation = shelfLocation.ifBlank { "Aisle Video Audit" },
                                totalCount = totalCount,
                                operatorNotes = notes,
                                mode = "VIDEO_AUDIT",
                                rawBoxCount = records.size,
                                mergedBoxCount = uniqueCount,
                                tileCount = 1,
                                durationMs = state.videoDurationMs,
                                barcode = state.linkedBarcode,
                                productName = state.linkedProductName,
                                expectedStock = state.linkedExpectedStock,
                                unitPrice = state.linkedUnitPrice,
                                syncStatus = initialSyncStatus,
                                syncConnectionId = syncConnectionId,
                                syncRecipientLabel = syncRecipientLabel,
                                depthMultiplier = depth
                            )

                            // Keep the confirmed row and optional photo-link attempt indivisible for capture.
                            processInventorySnapshotFence.withStableInventory {
                                val sessionId = repository.saveSession(session, records)
                                runCatching {
                                    if (state.linkedBarcode != null && state.linkedProductName != null) {
                                        repository.upsertProductFromReview(
                                            ProductCatalogEntity(
                                                barcode = state.linkedBarcode,
                                                name = state.linkedProductName,
                                                brand = state.linkedBrand ?: "",
                                                expectedStock = state.linkedExpectedStock ?: 0,
                                                unitPrice = state.linkedUnitPrice ?: 0.0,
                                                updatedAt = confirmation.wallTimeMs
                                            ), confirmation
                                        )
                                    }
                                }.onFailure {
                                    Log.w("InventoryReview", "Catalog refresh skipped: ${it.javaClass.simpleName}")
                                }

                                if (appContext != null && bestFrame != null) {
                                    runCatching {
                                        val savedPath = SessionPhotoStore.savePhoto(appContext, sessionId, bestFrame)
                                        if (savedPath != null) {
                                            repository.updatePhotoPath(sessionId, savedPath)
                                        }
                                    }
                                }

                                sessionId
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.e("VideoAuditViewModel", "Inventory save failed: ${failure.javaClass.simpleName}")
                        _uiState.update { current ->
                            if (current.generation == state.generation) current.copy(saveFailed = true)
                            else current
                        }
                        return@withContext
                    }
                    val cleared = VideoAuditUiState(generation = state.generation + 1)
                    if (completeSavedDraft(_uiState, state, cleared)) {
                        pickerAdmission.afterSavedDraftCleared(state.generation, cleared.generation)
                    } else {
                        // The database committed an earlier version of this review.
                        // Preserve edits, but do not allow the same capture/audit
                        // generation to insert a second inventory session.
                        _uiState.update { current ->
                            if (current.generation == state.generation) current.copy(
                                lastSavedSessionId = sessionId, committedEarlierSnapshot = true, saveFailed = false)
                            else current
                        }
                    }
                    // A committed session remains committed if notification or sync scheduling fails.
                    runCatching { onComplete(sessionId) }.onFailure {
                        Log.e(TAG, "Post-commit notification failed: ${it.javaClass.simpleName}")
                    }
                }
            } finally {
                _savingDrafts.update { it - state.generation }
            }
        }
        return true
    }

    fun toggleResolution() {
        val nextRes = if (_uiState.value.targetResolution == 640) 320 else 640
        _uiState.update { it.copy(targetResolution = nextRes) }
    }

    @MainThread
    fun reset() {
        cancelAudit()
        metadataJob?.cancel()
        _uiState.update { VideoAuditUiState(generation = it.generation + 1) }
        // Preview bitmaps can still be held by Compose or a save already in flight.
        // Drop the state reference rather than recycling a bitmap another consumer may draw.
    }
}
