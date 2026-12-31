package com.shelfpulse.ai.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.repository.ManualEvidenceCommitUncertainException
import com.shelfpulse.ai.data.repository.processCatalogWriteFence
import com.shelfpulse.ai.data.repository.processInventorySnapshotFence
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.domain.model.MANUAL_MARKER_HALF_SIZE
import com.shelfpulse.ai.domain.model.ManualMarkerMode
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import com.shelfpulse.ai.domain.model.Telemetry
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ScanMode {
    SINGLE_640,
    SAHI_2X2,
    SAHI_3X3
}

enum class PhotoScanStatus { IDLE, RUNNING, READY, FAILED, MANUAL_REVIEW }

// Manual capture tickets are draft generations, not synthetic native-model epochs.
internal fun manualCaptureAccepted(ticket: Long?, generation: Long, hasBitmap: Boolean, requireEmpty: Boolean): Boolean =
    ticket != null && ticket == generation && (!requireEmpty || !hasBitmap)

private const val SINGLE_PHOTO_NATIVE_CONFIDENCE = 0.25f
private const val DEFAULT_PHOTO_DISPLAY_CONFIDENCE = 0.32f

data class SnapVerifyUiState(
    internal val generation: Long = 0L,
    val capturedBitmap: Bitmap? = null,
    val detections: List<DetectionResult> = emptyList(),
    val telemetry: Telemetry = Telemetry(),
    val scanStatus: PhotoScanStatus = PhotoScanStatus.IDLE,
    val scanMode: ScanMode = ScanMode.SINGLE_640,
    val confThresh: Float = 0.32f,
    val nmsThresh: Float = 0.45f,
    val isSaved: Boolean = false,
    val lastSavedSessionId: Long? = null,
    val committedEarlierSnapshot: Boolean = false,
    val saveFailed: Boolean = false,
    val saveOutcomeUncertain: Boolean = false,
    val liveConfFilter: Float = DEFAULT_PHOTO_DISPLAY_CONFIDENCE,
    val showLabels: Boolean = false,
    val selectedBoxIndex: Int? = null,
    val flashMode: Int = 2, // ImageCapture.FLASH_MODE_OFF
    val isTorchOn: Boolean = false,
    val depthMultiplier: Int = 1,
    val linkedBarcode: String? = null,
    val linkedProductName: String? = null,
    val linkedBrand: String? = null,
    val linkedExpectedStock: Int? = null,
    val linkedUnitPrice: Double? = null,
    // Typed report metadata belongs to this exact in-memory photo draft.
    internal val reviewShelfLocation: String = "",
    internal val reviewOperatorNotes: String = "",
    // In-memory UI selection owned by the exact photo generation; never persisted.
    internal val manualMarkerModeGeneration: Long? = null,
    internal val manualMarkerModeSelection: ManualMarkerMode = ManualMarkerMode.ADD
) {
    internal val manualMarkerMode: ManualMarkerMode get() =
        if (manualMarkerModeGeneration == generation) manualMarkerModeSelection else ManualMarkerMode.ADD
    val isProcessing: Boolean get() = scanStatus == PhotoScanStatus.RUNNING
    val isManualReview: Boolean get() = scanStatus == PhotoScanStatus.MANUAL_REVIEW
    val canSaveResult: Boolean get() = scanStatus == PhotoScanStatus.READY ||
        (isManualReview && capturedBitmap != null && detections.all { it.isManualMarker })

    val effectiveCount: Int
        get() = detections.count { !it.isExcluded }

    val visibleDetections: List<DetectionResult>
        get() = detections.filter { it.isManualMarker || it.score >= liveConfFilter }

    val visibleCount: Int
        get() = visibleDetections.count { !it.isExcluded }

    // Review guidance only: never promote a candidate to the visible or saved count.
    val showLowConfidenceReviewHint: Boolean
        get() = scanStatus == PhotoScanStatus.READY && scanMode == ScanMode.SINGLE_640 &&
            !isSaved && liveConfFilter == DEFAULT_PHOTO_DISPLAY_CONFIDENCE &&
            visibleCount == 0 &&
            detections.none { it.isExcluded || it.isManualMarker } &&
            detections.any { it.score >= SINGLE_PHOTO_NATIVE_CONFIDENCE && it.score < liveConfFilter }

    val canCommitReview: Boolean get() = canSaveResult && lastSavedSessionId == null && !saveOutcomeUncertain

    val frontFacings: Int
        get() = visibleCount

    val totalCountWithDepth: Int
        get() = frontFacings * depthMultiplier.coerceIn(1, 20)

    val variance: Int?
        get() = linkedExpectedStock?.takeIf { canSaveResult }?.let { totalCountWithDepth - it }

    val totalFinancialValue: Double?
        get() = linkedUnitPrice?.takeIf { canSaveResult }?.let { totalCountWithDepth * it }
}

class SnapVerifyViewModel(
    private val nativeEngine: ShelfPulseNativeEngine,
    private val repository: InventoryRepository,
    val manualOnly: Boolean = false
) : ViewModel() {

    private val _uiState = MutableStateFlow(SnapVerifyUiState())
    val uiState: StateFlow<SnapVerifyUiState> = _uiState.asStateFlow()

    private var inferenceJob: Job? = null
    private val _savingDrafts = MutableStateFlow<Set<Long>>(emptySet())
    val savingDrafts: StateFlow<Set<Long>> = _savingDrafts.asStateFlow()

    internal fun captureModelEpoch(): Long? = nativeEngine.detectorEpoch()
    internal fun captureTicket(): Long? = if (manualOnly) _uiState.value.generation else captureModelEpoch()
    private val pickerAdmission = PickerAdmission()
    private val _pickerOutstanding = MutableStateFlow<String?>(null)
    internal val pickerOutstanding = _pickerOutstanding.asStateFlow()

    @MainThread
    internal fun pendingPickerId(): String? = pickerAdmission.outstandingId

    @MainThread
    internal fun beginPicker(): Boolean =
        pickerAdmission.begin(captureTicket(), _uiState.value.generation).also {
            _pickerOutstanding.value = pickerAdmission.outstandingId
        }

    @MainThread
    internal fun consumePicker(expectedId: String?): Long? =
        pickerAdmission.consume(captureTicket(), _uiState.value.generation, expectedId).also {
            _pickerOutstanding.value = pickerAdmission.outstandingId
        }

    @MainThread
    internal fun cancelPicker(expectedId: String?) {
        pickerAdmission.cancel(expectedId)
        _pickerOutstanding.value = pickerAdmission.outstandingId
    }

    @MainThread
    fun setScanMode(mode: ScanMode) {
        if (manualOnly || _uiState.value.scanMode == mode) return
        val currentBitmap = _uiState.value.capturedBitmap
        if (currentBitmap != null) {
            runInference(currentBitmap, mode)
        } else {
            _uiState.update { it.copy(scanMode = mode) }
        }
    }

    @MainThread
    internal fun setManualMarkerMode(
        expectedGeneration: Long,
        expectedMode: ManualMarkerMode,
        mode: ManualMarkerMode
    ) {
        if (!manualOnly) return
        _uiState.update { current ->
            if (current.generation != expectedGeneration || current.manualMarkerMode != expectedMode ||
                !current.isManualReview || !current.canCommitReview ||
                current.generation in _savingDrafts.value || _pickerOutstanding.value != null) current
            else current.copy(manualMarkerModeGeneration = current.generation, manualMarkerModeSelection = mode)
        }
    }

    fun setDepthMultiplier(depth: Int) {
        _uiState.update { it.copy(depthMultiplier = depth.coerceIn(1, 20)) }
    }

    fun setLiveConfFilter(thresh: Float) {
        if (!manualOnly) _uiState.update { it.copy(liveConfFilter = thresh.coerceIn(0.25f, 0.75f)) }
    }

    fun toggleLabels() {
        _uiState.update { it.copy(showLabels = !it.showLabels) }
    }

    fun selectBox(index: Int?) {
        _uiState.update { it.copy(selectedBoxIndex = index) }
    }

    fun cycleFlashMode() {
        _uiState.update { current ->
            // OFF (2) -> AUTO (0) -> ON (1) -> OFF (2)
            val nextMode = when (current.flashMode) {
                2 -> 0 // OFF -> AUTO
                0 -> 1 // AUTO -> ON
                else -> 2 // ON -> OFF
            }
            current.copy(flashMode = nextMode)
        }
    }

    fun toggleTorch() {
        _uiState.update { it.copy(isTorchOn = !it.isTorchOn) }
    }

    fun linkSku(barcode: String, productName: String, brand: String, expectedStock: Int, unitPrice: Double) {
        _uiState.update {
            it.copy(
                linkedBarcode = barcode.ifBlank { null },
                linkedProductName = productName.ifBlank { null },
                linkedBrand = brand.ifBlank { null },
                linkedExpectedStock = expectedStock.takeIf { s -> s > 0 },
                linkedUnitPrice = unitPrice.takeIf { p -> p > 0.0 }
            )
        }
    }

    fun clearLinkedSku() {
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

    // Called on Main by the originating screen. Retired epochs must not
    // cancel active inference or create a draft, even after a successful Retry.
    @MainThread
    fun processCapturedBitmap(bitmap: Bitmap, epoch: Long?): Boolean =
        if (manualOnly) enterManualReview(bitmap, epoch, requireEmpty = true)
        else runInference(bitmap, _uiState.value.scanMode, epoch, requireEmpty = true)

    @MainThread
    fun processImportedBitmap(bitmap: Bitmap, epoch: Long?): Boolean =
        if (manualOnly) enterManualReview(bitmap, epoch, requireEmpty = false)
        else runInference(bitmap, _uiState.value.scanMode, epoch)

    /** A manual photo is never a completed inference or a zero-detection claim. */
    private fun enterManualReview(bitmap: Bitmap, ticket: Long?, requireEmpty: Boolean): Boolean {
        val current = _uiState.value
        if (!manualCaptureAccepted(ticket, current.generation, current.capturedBitmap != null, requireEmpty)) return false
        inferenceJob?.cancel()
        _uiState.value = current.copy(
            generation = current.generation + 1, capturedBitmap = bitmap,
            reviewShelfLocation = "", reviewOperatorNotes = "",
            scanStatus = PhotoScanStatus.MANUAL_REVIEW, detections = emptyList(),
            telemetry = Telemetry(targetResolution = 0, tileCount = 0),
            selectedBoxIndex = null, isSaved = false, lastSavedSessionId = null,
            committedEarlierSnapshot = false, saveFailed = false, saveOutcomeUncertain = false
        )
        return true
    }

    private fun runInference(
        bitmap: Bitmap,
        mode: ScanMode,
        epoch: Long? = captureModelEpoch(),
        requireEmpty: Boolean = false
    ): Boolean = nativeEngine.admitForDetectorEpoch(epoch) {
        if (requireEmpty && _uiState.value.capturedBitmap != null) return@admitForDetectorEpoch false
        inferenceJob?.cancel()
        val nms = _uiState.value.nmsThresh
        _uiState.update {
            it.copy(
                generation = it.generation + 1,
                reviewShelfLocation = "", reviewOperatorNotes = "",
                capturedBitmap = bitmap,
                scanMode = mode,
                scanStatus = PhotoScanStatus.RUNNING,
                detections = emptyList(),
                telemetry = Telemetry(),
                selectedBoxIndex = null,
                isSaved = false,
                lastSavedSessionId = null,
                committedEarlierSnapshot = false,
                saveFailed = false, saveOutcomeUncertain = false
            )
        }

        // The main-thread state update after withContext is cancellable, so a stale
        // native result cannot replace a later capture, mode selection or reset.
        inferenceJob = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.Default) {
                    nativeEngine.runForDetectorEpoch(epoch) {
                        when (mode) {
                            ScanMode.SINGLE_640 -> nativeEngine.detectBitmapOrNull(bitmap, SINGLE_PHOTO_NATIVE_CONFIDENCE, nms)
                            ScanMode.SAHI_2X2 -> nativeEngine.detectBitmapTiled(bitmap, confThresh = 0.25f, gridSize = 2)
                            ScanMode.SAHI_3X3 -> nativeEngine.detectBitmapTiled(bitmap, confThresh = 0.25f, gridSize = 3)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Log.w("SnapVerify", "Photo inference did not complete", e)
                null
            } catch (e: LinkageError) {
                Log.w("SnapVerify", "Native inference unavailable", e)
                null
            }

            ensureActive()
            val accepted = result != null && nativeEngine.admitForDetectorEpoch(epoch) {
                _uiState.update {
                    it.copy(detections = result.first, telemetry = result.second, scanStatus = PhotoScanStatus.READY)
                }
                true
            } == true
            if (!accepted) _uiState.update { it.copy(scanStatus = PhotoScanStatus.FAILED) }
        }
        true
    } == true

    fun toggleBoxExclusion(index: Int) {
        _uiState.update { current ->
            if (!current.canSaveResult) return@update current
            val targetList = current.visibleDetections
            if (index in targetList.indices) {
                val target = targetList[index]
                val updated = current.detections.map { det ->
                    if (det.id == target.id) det.copy(isExcluded = !det.isExcluded) else det
                }
                current.copy(detections = updated, selectedBoxIndex = index)
            } else {
                current
            }
        }
    }

    fun addManualMarker(imgX: Float, imgY: Float) {
        _uiState.update { current ->
            if (!current.canSaveResult) return@update current
            val markerHalfSize = MANUAL_MARKER_HALF_SIZE
            val manualDetection = DetectionResult(
                x1 = (imgX - markerHalfSize).coerceIn(0f, 1f),
                y1 = (imgY - markerHalfSize).coerceIn(0f, 1f),
                x2 = (imgX + markerHalfSize).coerceIn(0f, 1f),
                y2 = (imgY + markerHalfSize).coerceIn(0f, 1f),
                score = if (current.isManualReview) 0f else 1.0f,
                classId = 0,
                trackId = -1,
                isManualMarker = true,
                isExcluded = false
            )
            current.copy(detections = current.detections + manualDetection)
        }
    }

    @MainThread
    internal fun setReviewShelfLocation(expectedGeneration: Long, value: String) =
        updateReviewMetadata(expectedGeneration) { it.copy(reviewShelfLocation = value) }

    @MainThread
    internal fun setReviewOperatorNotes(expectedGeneration: Long, value: String) =
        updateReviewMetadata(expectedGeneration) { it.copy(reviewOperatorNotes = value) }

    @MainThread
    private fun updateReviewMetadata(expectedGeneration: Long, edit: (SnapVerifyUiState) -> SnapVerifyUiState) {
        _uiState.update { current ->
            if (current.generation != expectedGeneration || !current.canCommitReview ||
                current.generation in _savingDrafts.value) current
            else edit(current)
        }
    }

    @MainThread
    fun saveSession(
        expectedGeneration: Long,
        initialSyncStatus: String = "LOCAL_ONLY",
        context: Context? = null,
        syncConnectionId: String? = null,
        syncRecipientLabel: String? = null,
        onComplete: (Long) -> Unit = {}
    ): Boolean {
        val captured = _uiState.value
        // A delayed dialog callback must not commit whichever capture happens
        // to be current. Capture its exact generation and metadata together.
        if (captured.generation != expectedGeneration || !captured.canCommitReview ||
            captured.generation in _savingDrafts.value) return false
        val state = captured.copy(saveFailed = false)
        val confirmation = processCatalogWriteFence.confirm()
        _savingDrafts.update { it + state.generation }
        _uiState.update { if (it.generation == state.generation) it.copy(saveFailed = false) else it }
        val appContext = context?.applicationContext
        val validDetections = state.visibleDetections.filter { !it.isExcluded }
        val capturedBmp = state.capturedBitmap

        viewModelScope.launch {
            try {
                // Once a save is confirmed, finish local persistence and its
                // notification together even if the Activity owner is cleared.
                withContext(NonCancellable) {
                    val sessionId = try {
                        withContext(Dispatchers.IO) {
                            val frontCount = validDetections.size
                            val depth = state.depthMultiplier.coerceIn(1, 20)
                            val session = InventorySession(
                                shelfLocation = state.reviewShelfLocation.ifBlank { "Unspecified Shelf" },
                                totalCount = frontCount * depth,
                                operatorNotes = state.reviewOperatorNotes,
                                mode = if (state.isManualReview) MANUAL_SNAP_MODE else when (state.scanMode) {
                                    ScanMode.SAHI_2X2 -> "SNAP_VERIFY_SAHI_2X2"
                                    ScanMode.SAHI_3X3 -> "SNAP_VERIFY_SAHI_3X3"
                                    ScanMode.SINGLE_640 -> "SNAP_VERIFY"
                                },
                                rawBoxCount = state.telemetry.rawBoxCount,
                                mergedBoxCount = state.telemetry.mergedBoxCount,
                                tileCount = state.telemetry.tileCount,
                                durationMs = state.telemetry.totalLatencyMs.toLong(),
                                barcode = state.linkedBarcode,
                                productName = state.linkedProductName,
                                expectedStock = state.linkedExpectedStock,
                                unitPrice = state.linkedUnitPrice,
                                syncStatus = if (state.isManualReview) "LOCAL_ONLY" else initialSyncStatus,
                                syncConnectionId = if (state.isManualReview) null else syncConnectionId,
                                syncRecipientLabel = if (state.isManualReview) null else syncRecipientLabel,
                                depthMultiplier = depth
                            )

                            val records = validDetections.map { det ->
                                ShelfScanRecord(
                                    sessionId = 0,
                                    x1 = det.x1,
                                    y1 = det.y1,
                                    x2 = det.x2,
                                    y2 = det.y2,
                                    confidence = det.score,
                                    classId = det.classId,
                                    trackId = det.trackId,
                                    isManual = det.isManualMarker
                                )
                            }

                            // The logical backup snapshot cannot observe the
                            // committed session before its optional photo link settles.
                            processInventorySnapshotFence.withStableInventory {
                                val sessionId = if (state.isManualReview) {
                                    repository.saveManualSessionWithPhoto(session, records, requireNotNull(appContext), requireNotNull(capturedBmp))
                                } else repository.saveSession(session, records)
                                runCatching {
                                    if (!state.linkedBarcode.isNullOrBlank() && !state.linkedProductName.isNullOrBlank()) {
                                        repository.upsertProductFromReview(
                                            com.shelfpulse.ai.data.db.ProductCatalogEntity(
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

                                // Save photo to private internal storage and link to session
                                if (!state.isManualReview && appContext != null && capturedBmp != null) {
                                    runCatching {
                                        val savedPath = SessionPhotoStore.savePhoto(appContext, sessionId, capturedBmp)
                                        if (savedPath != null) {
                                            repository.updatePhotoPath(sessionId, savedPath)
                                        } else {
                                            Log.w("InventoryReview", "Session committed without a saved photo")
                                        }
                                    }.onFailure {
                                        Log.w("InventoryReview", "Session committed; photo link skipped: ${it.javaClass.simpleName}")
                                    }
                                }

                                sessionId
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.e("SnapVerifyViewModel", "Inventory save failed: ${failure.javaClass.simpleName}")
                        _uiState.update { current ->
                            if (current.generation == state.generation) current.copy(
                                saveFailed = failure !is ManualEvidenceCommitUncertainException,
                                saveOutcomeUncertain = failure is ManualEvidenceCommitUncertainException)
                            else current
                        }
                        return@withContext
                    }
                    val cleared = clearedState(state)
                    if (completeSavedDraft(_uiState, state, cleared)) {
                        pickerAdmission.afterSavedDraftCleared(state.generation, cleared.generation, manualOnly)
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
                        Log.e("SnapVerifyViewModel", "Post-commit notification failed: ${it.javaClass.simpleName}")
                    }
                }
            } finally {
                _savingDrafts.update { it - state.generation }
            }
        }
        return true
    }

    internal fun invalidateRunningInference() {
        if (_uiState.value.scanStatus != PhotoScanStatus.RUNNING) return
        inferenceJob?.cancel()
        _uiState.update {
            it.copy(scanStatus = PhotoScanStatus.FAILED, detections = emptyList(), telemetry = Telemetry())
        }
    }

    internal suspend fun awaitRetiredInference() {
        inferenceJob?.join()
    }

    @MainThread
    fun reset() {
        inferenceJob?.cancel()
        _uiState.update(::clearedState)
    }

    private fun clearedState(state: SnapVerifyUiState) = SnapVerifyUiState(
        generation = state.generation + 1,
        scanMode = state.scanMode,
        confThresh = state.confThresh,
        nmsThresh = state.nmsThresh,
        liveConfFilter = state.liveConfFilter,
        showLabels = state.showLabels,
        flashMode = state.flashMode,
        isTorchOn = state.isTorchOn
    )
}
