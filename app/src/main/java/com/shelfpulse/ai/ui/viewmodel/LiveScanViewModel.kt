package com.shelfpulse.ai.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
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
import com.shelfpulse.ai.nativebridge.TrackerAdmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Decision sampled while the eligible screen admits the initial request.
 * A lease observed here is sticky even if it releases before the native
 * worker would have acquired its monitor. The native guard still resolves
 * a Video claim that wins the monitor after this decision. */
internal enum class InitialLiveAdmission { SKIP, WAIT_FOR_VIDEO, CLAIM }

internal fun initialLiveAdmission(
    hasOwner: Boolean,
    waitingForVideo: Boolean,
    explicitRetry: Boolean,
    activeVideoEpoch: Long?
): InitialLiveAdmission {
    if (hasOwner || (explicitRetry && !waitingForVideo)) return InitialLiveAdmission.SKIP
    if (activeVideoEpoch != null) return InitialLiveAdmission.WAIT_FOR_VIDEO
    if (waitingForVideo && !explicitRetry) return InitialLiveAdmission.SKIP
    return InitialLiveAdmission.CLAIM
}

/** The native Video contention observation is independent of publishing a
 * Live owner into an eligible screen. A withdrawn screen must not erase
 * evidence that its initial request encountered a Video lease. Native
 * admission rechecks this gate under the tracker monitor, so a replacement
 * automatic request queued just before the observation cannot bypass it. */
internal class InitialLiveRetryGate {
    private val blocked = MutableStateFlow(false)
    val waiting = blocked.asStateFlow()
    fun observeVideoBusy() { blocked.value = true }
    fun admitNative(explicitRetry: Boolean, admit: () -> Boolean): Boolean =
        (!blocked.value || explicitRetry) && admit()
    fun publishClaimedOwner() { blocked.value = false }
}

enum class LiveFrameStatus { WAITING, READY, FAILED }

data class LiveScanUiState(
    val activeDetections: List<DetectionResult> = emptyList(),
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val cumulativeTrackCount: Int = 0,
    val telemetry: Telemetry = Telemetry(),
    val isPaused: Boolean = false,
    val isTorchOn: Boolean = false,
    val confThresh: Float = 0.30f,
    val nmsThresh: Float = 0.45f,
    val isVulkanBackend: Boolean = false,
    val targetResolution: Int = 320,
    val depthMultiplier: Int = 1,
    val linkedBarcode: String? = null,
    val linkedProductName: String? = null,
    val linkedBrand: String? = null,
    val linkedExpectedStock: Int? = null,
    val linkedUnitPrice: Double? = null,
    val isSaved: Boolean = false,
    val lastSavedSessionId: Long? = null,
    val lastCapturedBitmap: Bitmap? = null,
    val frameStatus: LiveFrameStatus = LiveFrameStatus.WAITING,
    internal val validatedDetectorEpoch: Long? = null,
    internal val validatedTallyRevision: Long? = null,
    internal val isDetachedReview: Boolean = false
) {
    val frontFacings: Int
        get() = cumulativeTrackCount.coerceAtLeast(activeDetections.size)

    val totalCountWithDepth: Int
        get() = frontFacings * depthMultiplier.coerceIn(1, 20)

    val canSaveLiveResult: Boolean get() = frameStatus == LiveFrameStatus.READY && !isDetachedReview
    internal val hasCertifiedTally: Boolean get() = frameStatus == LiveFrameStatus.READY &&
        validatedTallyRevision != null && validatedDetectorEpoch != null
    // A retired owner cannot receive another tracked frame. Its last complete
    // detector-certified tally can be reviewed even if it was not paused.
    internal fun canSaveRetiredTally(detectorEpoch: Long?): Boolean =
        hasCertifiedTally && !isSaved &&
            (isDetachedReview || validatedDetectorEpoch == detectorEpoch)
    // Preserve a deliberately frozen, valid tally: save/reset before switching
    // the backend, since a failed reload would retire the tracker.
    val canSwitchBackend: Boolean get() = !isDetachedReview && !(isPaused && canSaveLiveResult)

    val variance: Int?
        get() = linkedExpectedStock?.let { totalCountWithDepth - it }

    val totalFinancialValue: Double?
        get() = linkedUnitPrice?.let { totalCountWithDepth * it }
}

class LiveScanViewModel(
    private val nativeEngine: ShelfPulseNativeEngine,
    private val repository: InventoryRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(LiveScanUiState())
    val uiState: StateFlow<LiveScanUiState> = _uiState.asStateFlow()

    private val isProcessing = AtomicBoolean(false)
    private val _saving = MutableStateFlow(false)
    // Serialize the short save admission against inventory edits. Never hold
    // this lock while running native inference or database work.
    private val inventoryAdmission = LiveInventoryAdmission(_saving)
    private fun beginSave(): Boolean = inventoryAdmission.begin()
    private fun editInventory(transform: (LiveScanUiState) -> LiveScanUiState) {
        inventoryAdmission.edit { _uiState.update(transform) }
    }
    val saving = _saving.asStateFlow()
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()
    private val seenTrackIds = HashSet<Int>()

    private var lastFrameTimeNs: Long = 0L
    private var smoothedFps: Float = 0f
    // All accesses occur inside the native epoch fence. Even an empty/failed
    // frame can advance tracker state, so count equality is insufficient.
    private var counterRevision = 0L
    private val detectorReconcileLock = Any()
    private var observedDetectorEpoch: Long? = nativeEngine.detectorEpoch()

    // Creating a launcher Activity never changes the process tracker. Only
    // explicit eligible Live admission acquires an initial owner.
    private val liveOwner = MutableStateFlow<Long?>(null)
    val hasClaimedOwner: StateFlow<Boolean> = liveOwner.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val ownsTracker: StateFlow<Boolean> = combine(liveOwner, nativeEngine.liveOwnerChanges) { own, active ->
        own != null && own == active
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private val _recoveringOwner = MutableStateFlow(false)
    val recoveringOwner: StateFlow<Boolean> = _recoveringOwner.asStateFlow()

    init {
        viewModelScope.launch {
            // Reconcile both certified and uncertified sessions against the
            // monotonic detector epoch, even if a transient failure is conflated.
            nativeEngine.detectorEpochChanges.collect { reconcileDetectorEpoch() }
        }
    }

    private val ownerAdmissionLock = Any()
    private var eligibleLiveScreen: Any? = null
    private var pendingOwnerClaim: TrackerAdmission? = null

    // A blocked initial request requires an explicit retry after Video
    // releases. Lifecycle reconciliation alone must not steal the tracker.
    private val initialRetryGate = InitialLiveRetryGate()
    val waitingForVideo = initialRetryGate.waiting

    private fun withdrawOwnerClaimLocked() {
        pendingOwnerClaim?.cancel()
        pendingOwnerClaim = null
        _recoveringOwner.value = false
    }

    internal fun setLiveScreenEligible(screen: Any, eligible: Boolean) = synchronized(ownerAdmissionLock) {
        if (eligible) {
            if (eligibleLiveScreen !== screen) {
                withdrawOwnerClaimLocked()
                eligibleLiveScreen = screen
            }
        } else if (eligibleLiveScreen === screen) {
            eligibleLiveScreen = null
            withdrawOwnerClaimLocked()
        }
    }

    private fun beginOwnerClaim(): Pair<TrackerAdmission, Long>? = synchronized(ownerAdmissionLock) {
        if (eligibleLiveScreen == null || pendingOwnerClaim != null || !nativeEngine.modelReady.value) return@synchronized null
        val detector = nativeEngine.detectorEpoch() ?: return@synchronized null
        val permit = TrackerAdmission()
        pendingOwnerClaim = permit
        _recoveringOwner.value = true
        permit to detector
    }

    private fun publishOwnerIfCurrent(permit: TrackerAdmission, action: () -> Unit) = synchronized(ownerAdmissionLock) {
        if (pendingOwnerClaim === permit && eligibleLiveScreen != null) action()
    }

    private fun finishOwnerClaim(permit: TrackerAdmission) = synchronized(ownerAdmissionLock) {
        if (pendingOwnerClaim === permit) {
            pendingOwnerClaim = null
            _recoveringOwner.value = false
        }
    }

    internal fun admitInitialLiveOwner() = claimInitialLiveOwner(explicitRetry = false)

    fun retryInitialLiveOwner() = claimInitialLiveOwner(explicitRetry = true)

    private fun claimInitialLiveOwner(explicitRetry: Boolean) {
        val claim = synchronized(ownerAdmissionLock) {
            if (eligibleLiveScreen == null || pendingOwnerClaim != null || !nativeEngine.modelReady.value)
                return@synchronized null
            when (initialLiveAdmission(liveOwner.value != null, waitingForVideo.value,
                explicitRetry, nativeEngine.activeVideoTrackerEpoch.value)) {
                InitialLiveAdmission.SKIP -> null
                InitialLiveAdmission.WAIT_FOR_VIDEO -> {
                    // Do not schedule a worker just to discover a lease that
                    // the eligible screen has already observed. It may finish
                    // before that worker reaches the native monitor.
                    initialRetryGate.observeVideoBusy()
                    null
                }
                InitialLiveAdmission.CLAIM -> beginOwnerClaim()
            }
        } ?: return
        val (permit, detector) = claim
        viewModelScope.launch {
            try {
                val replacement = withContext(Dispatchers.Default) {
                    nativeEngine.claimFreshLiveOwner(detector,
                        { initialRetryGate.admitNative(explicitRetry, permit::tryClaim) },
                        initialRetryGate::observeVideoBusy)
                }
                publishOwnerIfCurrent(permit) {
                    if (replacement != null) {
                        initialRetryGate.publishClaimedOwner()
                        clearLocalCounter(LiveFrameStatus.WAITING)
                        liveOwner.value = replacement
                    }
                }
            } finally {
                finishOwnerClaim(permit)
            }
        }
    }

    override fun onCleared() {
        synchronized(ownerAdmissionLock) {
            eligibleLiveScreen = null
            withdrawOwnerClaimLocked()
        }
        super.onCleared()
    }

    private fun reconcileDetectorEpoch() = synchronized(detectorReconcileLock) {
        val current = nativeEngine.detectorEpoch()
        if (observedDetectorEpoch != current) {
            // Detector replacement serializes behind prior native frames; a
            // new frame also reconciles before it can use this local tracker set.
            observedDetectorEpoch = current
            synchronized(seenTrackIds) { seenTrackIds.clear() }
            lastFrameTimeNs = 0L
            smoothedFps = 0f
            _uiState.update { reconcileDetectorReplacement(it, current) }
        } else {
            _uiState.update { reconcileCertifiedDetector(it, current) }
        }
    }

    internal fun captureModelEpoch(): Long? {
        reconcileDetectorEpoch()
        val owner = liveOwner.value ?: return null
        return if (_uiState.value.isDetachedReview) null else nativeEngine.modelEpochForLiveOwner(owner)
    }

    internal fun canSaveRetiredTally(state: LiveScanUiState = _uiState.value): Boolean {
        val owner = liveOwner.value ?: return false
        val detector = nativeEngine.detectorEpoch()
        val reconciled = reconcileCertifiedDetector(state, detector)
        return if (reconciled.isDetachedReview) reconciled.canSaveRetiredTally(null)
        else owner != nativeEngine.liveOwnerChanges.value &&
            nativeEngine.modelReady.value && reconciled.canSaveRetiredTally(detector)
    }

    // An explicit operator reset may regain ownership after a simultaneous
    // exported Activity retired this owner. Never automatically steal it.
    fun recoverRetiredOwner() {
        reconcileDetectorEpoch()
        if (liveOwner.value == null || (!_uiState.value.isDetachedReview && liveOwner.value == nativeEngine.liveOwnerChanges.value) ||
            !nativeEngine.modelReady.value || _saving.value || nativeEngine.activeVideoTrackerEpoch.value != null) return
        val (permit, detector) = beginOwnerClaim() ?: return
        viewModelScope.launch {
            try {
                val replacement = withContext(Dispatchers.Default) {
                    nativeEngine.claimFreshLiveOwner(detector, permit::tryClaim)
                } ?: return@launch
                // A failed reset or withdrawn screen must preserve the old tally.
                if (!nativeEngine.modelReady.value) return@launch
                publishOwnerIfCurrent(permit) {
                    synchronized(seenTrackIds) { seenTrackIds.clear() }
                    clearLocalCounter(LiveFrameStatus.WAITING)
                    _uiState.update { it.copy(isPaused = false) }
                    liveOwner.value = replacement
                }
            } finally {
                finishOwnerClaim(permit)
            }
        }
    }

    fun processRgbaFrame(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        modelEpoch: Long? = captureModelEpoch()
    ) {
        if (_uiState.value.isPaused) return
        if (!isProcessing.compareAndSet(false, true)) return

        try {
            nativeEngine.runForModelEpoch(modelEpoch) {
                reconcileDetectorEpoch()
                if (_uiState.value.isPaused || _uiState.value.isDetachedReview) return@runForModelEpoch
                ++counterRevision
                val nowNs = System.nanoTime()
                val wallFps = if (lastFrameTimeNs > 0L) {
                    val dtSec = (nowNs - lastFrameTimeNs) / 1_000_000_000.0f
                    if (dtSec > 0f) (1.0f / dtSec).coerceAtMost(120f) else 0f
                } else 0f
                lastFrameTimeNs = nowNs

                // Exponential Moving Average (alpha = 0.2)
                smoothedFps = if (smoothedFps == 0f) {
                    wallFps
                } else {
                    0.2f * wallFps + 0.8f * smoothedFps
                }

                val orientedWidth = if (rotationDegrees == 90 || rotationDegrees == 270) height else width
                val orientedHeight = if (rotationDegrees == 90 || rotationDegrees == 270) width else height

                val result = try {
                    nativeEngine.detectRgba(
                        rgbaBuffer = rgbaBuffer,
                        width = width,
                        height = height,
                        rowStride = rowStride,
                        rotationDegrees = rotationDegrees,
                        confThresh = _uiState.value.confThresh,
                        nmsThresh = _uiState.value.nmsThresh,
                        enableTracking = true,
                        targetSize = _uiState.value.targetResolution
                    )
                } catch (_: UnsatisfiedLinkError) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
                if (result == null) {
                    _uiState.update {
                        if (it.isPaused) it else it.copy(
                            frameStatus = LiveFrameStatus.FAILED,
                            validatedDetectorEpoch = null,
                            validatedTallyRevision = null,
                            activeDetections = emptyList(),
                            telemetry = Telemetry()
                        )
                    }
                    return@runForModelEpoch
                }
                val (detections, telem) = result

                // Track unique cumulative track IDs
                synchronized(seenTrackIds) {
                    for (det in detections) {
                        if (det.trackId > 0) {
                            seenTrackIds.add(det.trackId)
                        }
                    }
                }

                val currentCumulative = synchronized(seenTrackIds) { seenTrackIds.size }
                val updatedTelemetry = telem.copy(
                    fps = if (smoothedFps > 0f) smoothedFps else telem.fps,
                    targetResolution = _uiState.value.targetResolution
                )

                _uiState.update {
                    if (it.isPaused) it else it.copy(
                        frameStatus = LiveFrameStatus.READY,
                        validatedDetectorEpoch = nativeEngine.detectorEpoch(),
                        validatedTallyRevision = counterRevision,
                        isSaved = false,
                        lastSavedSessionId = null,
                        activeDetections = detections,
                        frameWidth = orientedWidth,
                        frameHeight = orientedHeight,
                        cumulativeTrackCount = currentCumulative,
                        telemetry = updatedTelemetry,
                        isVulkanBackend = updatedTelemetry.isVulkanActive
                    )
                }
            }
        } finally {
            isProcessing.set(false)
        }
    }

    fun processFrame(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotationDegrees: Int,
        modelEpoch: Long? = captureModelEpoch()
    ) {
        if (_uiState.value.isPaused) return
        if (!isProcessing.compareAndSet(false, true)) return

        viewModelScope.launch(Dispatchers.Default) {
            try {
                nativeEngine.runForModelEpoch(modelEpoch) {
                    reconcileDetectorEpoch()
                    if (_uiState.value.isPaused || _uiState.value.isDetachedReview) return@runForModelEpoch
                    ++counterRevision
                    val nowNs = System.nanoTime()
                    val wallFps = if (lastFrameTimeNs > 0L) {
                        val dtSec = (nowNs - lastFrameTimeNs) / 1_000_000_000.0f
                        if (dtSec > 0f) (1.0f / dtSec).coerceAtMost(120f) else 0f
                    } else 0f
                    lastFrameTimeNs = nowNs

                    // Exponential Moving Average (alpha = 0.2)
                    smoothedFps = if (smoothedFps == 0f) {
                        wallFps
                    } else {
                        0.2f * wallFps + 0.8f * smoothedFps
                    }

                    val orientedWidth = if (rotationDegrees == 90 || rotationDegrees == 270) height else width
                    val orientedHeight = if (rotationDegrees == 90 || rotationDegrees == 270) width else height

                    val (detections, telem) = nativeEngine.detectYuv(
                        yBuffer = yBuffer,
                        uBuffer = uBuffer,
                        vBuffer = vBuffer,
                        width = width,
                        height = height,
                        yRowStride = yRowStride,
                        uvRowStride = uvRowStride,
                        uvPixelStride = uvPixelStride,
                        rotationDegrees = rotationDegrees,
                        confThresh = _uiState.value.confThresh,
                        nmsThresh = _uiState.value.nmsThresh,
                        enableTracking = true
                    )

                    // Track unique cumulative track IDs
                    synchronized(seenTrackIds) {
                        for (det in detections) {
                            if (det.trackId > 0) {
                                seenTrackIds.add(det.trackId)
                            }
                        }
                    }

                    val currentCumulative = synchronized(seenTrackIds) { seenTrackIds.size }
                    val updatedTelemetry = telem.copy(
                        fps = if (smoothedFps > 0f) smoothedFps else telem.fps,
                        targetResolution = _uiState.value.targetResolution
                    )

                    _uiState.update {
                        if (it.isPaused) it else it.copy(
                            // Legacy YUV path does not certify a complete RGBA packet.
                            frameStatus = LiveFrameStatus.WAITING,
                            validatedDetectorEpoch = null,
                            validatedTallyRevision = null,
                            activeDetections = detections,
                            frameWidth = orientedWidth,
                            frameHeight = orientedHeight,
                            cumulativeTrackCount = currentCumulative,
                            telemetry = updatedTelemetry,
                            isVulkanBackend = updatedTelemetry.isVulkanActive
                        )
                    }
                }
            } finally {
                isProcessing.set(false)
            }
        }
    }

    fun toggleBackend(): Boolean {
        val nextGpu = !_uiState.value.isVulkanBackend
        val success = nativeEngine.runForModelEpoch(captureModelEpoch()) {
            if (!_uiState.value.canSwitchBackend) return@runForModelEpoch false
            nativeEngine.setBackend(nextGpu)
        } == true
        if (success) {
            _uiState.update {
                it.copy(
                    isVulkanBackend = nextGpu,
                    telemetry = it.telemetry.copy(isVulkanActive = nextGpu)
                )
            }
        }
        return success
    }

    fun toggleResolution() {
        val nextRes = if (_uiState.value.targetResolution == 320) 640 else 320
        _uiState.update { it.copy(targetResolution = nextRes) }
    }

    fun togglePause() {
        nativeEngine.admitForModelEpoch(captureModelEpoch()) {
            _uiState.update { it.copy(isPaused = !it.isPaused) }
        }
    }

    fun toggleTorch() {
        _uiState.update { it.copy(isTorchOn = !it.isTorchOn) }
    }

    fun resetCounter() {
        nativeEngine.runForModelEpoch(captureModelEpoch()) { resetCurrentCounter() }
    }

    private fun resetCurrentCounter() {
        ++counterRevision
        synchronized(seenTrackIds) { seenTrackIds.clear() }
        nativeEngine.resetTracker()
        clearLocalCounter(LiveFrameStatus.WAITING)
    }

    private fun clearLocalCounter(status: LiveFrameStatus) {
        lastFrameTimeNs = 0L
        smoothedFps = 0f
        _uiState.update {
            it.copy(
                frameStatus = status,
                validatedDetectorEpoch = null,
                validatedTallyRevision = null,
                isDetachedReview = false,
                activeDetections = emptyList(),
                cumulativeTrackCount = 0,
                telemetry = Telemetry(),
                lastCapturedBitmap = null,
                isSaved = false,
                lastSavedSessionId = null
            )
        }
    }

    /** Never reset JNI here. A stale readiness event must not wipe a reloaded detector. */
    internal fun invalidateModelTracking() = synchronized(detectorReconcileLock) {
        if (nativeEngine.detectorEpoch() != null) {
            reconcileDetectorEpoch()
        } else {
            observedDetectorEpoch = null
            synchronized(seenTrackIds) { seenTrackIds.clear() }
            lastFrameTimeNs = 0L
            smoothedFps = 0f
            _uiState.update(::detachCertifiedTallyOrInvalidate)
        }
    }

    fun setDepthMultiplier(depth: Int) {
        editInventory { it.copy(depthMultiplier = depth.coerceIn(1, 20)) }
    }

    fun linkSku(
        barcode: String,
        productName: String,
        brand: String?,
        expectedStock: Int?,
        unitPrice: Double?
    ) {
        editInventory {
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
        editInventory {
            it.copy(
                linkedBarcode = null,
                linkedProductName = null,
                linkedBrand = null,
                linkedExpectedStock = null,
                linkedUnitPrice = null
            )
        }
    }

    fun updateCapturedBitmap(bitmap: Bitmap?) {
        _uiState.update { it.copy(lastCapturedBitmap = bitmap) }
    }

    fun setConfidence(threshold: Float) {
        _uiState.update { it.copy(confThresh = threshold) }
    }

    fun setNms(threshold: Float) {
        _uiState.update { it.copy(nmsThresh = threshold) }
    }

    fun saveSession(
        shelfLocation: String,
        notes: String,
        initialSyncStatus: String = "LOCAL_ONLY",
        context: Context? = null,
        resetAfterSave: Boolean = false,
        syncConnectionId: String? = null,
        syncRecipientLabel: String? = null,
        onComplete: (Long) -> Unit = {}
    ): Boolean {
        val epoch = captureModelEpoch() ?: return false
        if (!beginSave()) return false
        val snapshot = nativeEngine.admitForModelEpoch(epoch) {
            _uiState.value.takeIf { it.canSaveLiveResult && !it.isSaved &&
                it.validatedTallyRevision != null &&
                it.validatedDetectorEpoch == nativeEngine.detectorEpoch() }
        }
        if (snapshot == null) {
            _saving.value = false
            return false
        }
        val state = snapshot
        startSave(state, shelfLocation, notes, initialSyncStatus, context?.applicationContext, updateCatalog = true, syncConnectionId = syncConnectionId, syncRecipientLabel = syncRecipientLabel) { sessionId ->
            val completed = withContext(Dispatchers.Default) {
                nativeEngine.runForModelEpoch(epoch) {
                    if (acknowledgeSavedLiveTally(_uiState, state, sessionId) && resetAfterSave) {
                        resetCurrentCounter()
                    }
                    true
                }
            }
            // Ownership may have changed after admission. Acknowledge only
            // the committed frame identity; never reset the next owner's tracker.
            if (completed == null) acknowledgeSavedLiveTally(_uiState, state, sessionId)
            onComplete(sessionId)
        }
        return true
    }

    /** Explicit local-only save of the retired, frozen tally, without JNI or sync. */
    fun saveRetiredSession(shelfLocation: String, notes: String): Boolean {
        if (_recoveringOwner.value || !beginSave()) return false
        reconcileDetectorEpoch()
        val current = _uiState.value
        val state = if (current.isDetachedReview) {
            current.takeIf { canSaveRetiredTally(it) }
        } else {
            val epoch = nativeEngine.detectorEpoch()
            nativeEngine.admitForDetectorEpoch(epoch) {
                _uiState.value.takeIf { canSaveRetiredTally(it) && !it.isDetachedReview }
            } ?: run {
                // Replacement may have raced with admission; one fresh
                // reconciliation can preserve the historical local-only tally.
                reconcileDetectorEpoch()
                _uiState.value.takeIf { it.isDetachedReview && canSaveRetiredTally(it) }
            }
        }
        if (state == null) {
            _saving.value = false
            return false
        }
        // No stale preview from the previous camera owner and no automatic ERP.
        startSave(state, shelfLocation, notes, "LOCAL_ONLY", null, updateCatalog = false) { sessionId ->
            acknowledgeSavedLiveTally(_uiState, state, sessionId)
        }
        return true
    }

    private fun startSave(
        state: LiveScanUiState,
        shelfLocation: String,
        notes: String,
        initialSyncStatus: String,
        context: Context?,
        updateCatalog: Boolean,
        syncConnectionId: String? = null,
        syncRecipientLabel: String? = null,
        onSaved: suspend (Long) -> Unit
    ) {
        _saveFailed.value = false
        val confirmation = processCatalogWriteFence.confirm()
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    val sessionId = try {
                        withContext(Dispatchers.IO) {
                            persistSnapshot(state, shelfLocation, notes, initialSyncStatus, context, updateCatalog, confirmation, syncConnectionId, syncRecipientLabel)
                        }
                    } catch (_: Exception) {
                        _saveFailed.value = true
                        return@withContext
                    }
                    // A confirmed database insertion must not be reported as
                    // failed because a subsequent UI notification throws.
                    runCatching { onSaved(sessionId) }
                }
            } finally {
                _saving.value = false
            }
        }
    }

    private suspend fun persistSnapshot(
        state: LiveScanUiState,
        shelfLocation: String,
        notes: String,
        initialSyncStatus: String,
        context: Context?,
        updateCatalog: Boolean,
        confirmation: com.shelfpulse.ai.data.repository.CatalogConfirmation,
        syncConnectionId: String?,
        syncRecipientLabel: String?
    ): Long {
        val snapshotDetections = state.activeDetections
        val capturedBmp = state.lastCapturedBitmap
        val depth = state.depthMultiplier.coerceIn(1, 20)
        val totalCount = state.totalCountWithDepth

        val session = InventorySession(
            shelfLocation = shelfLocation.ifBlank { "Live Shelf Scan" },
            totalCount = totalCount,
            operatorNotes = notes,
            mode = "LIVE_SCAN",
            rawBoxCount = state.telemetry.rawBoxCount,
            mergedBoxCount = state.telemetry.mergedBoxCount,
            tileCount = state.telemetry.tileCount,
            durationMs = state.telemetry.totalLatencyMs.toLong(),
            barcode = state.linkedBarcode,
            productName = state.linkedProductName,
            expectedStock = state.linkedExpectedStock,
            unitPrice = state.linkedUnitPrice,
            syncStatus = initialSyncStatus,
            syncConnectionId = syncConnectionId,
                                syncRecipientLabel = syncRecipientLabel,
            depthMultiplier = depth
        )

        val records = snapshotDetections.map { det ->
            ShelfScanRecord(
                sessionId = 0,
                x1 = det.x1,
                y1 = det.y1,
                x2 = det.x2,
                y2 = det.y2,
                confidence = det.score,
                classId = det.classId,
                trackId = det.trackId,
                isManual = false
            )
        }

        // Publish the confirmed session only after its optional photo link settles.
        return processInventorySnapshotFence.withStableInventory {
            val sessionId = repository.saveSession(session, records)
            runCatching {
                // Detached review keeps historical SKU details in the session only;
                // it cannot overwrite a newer catalog entry. The session + records
                // are already inserted together in InventoryDao.saveFullSession.
                if (updateCatalog && state.linkedBarcode != null && state.linkedProductName != null) {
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
                android.util.Log.w("InventoryReview", "Catalog refresh skipped: ${it.javaClass.simpleName}")
            }

            if (context != null && capturedBmp != null) {
                // Inventory is already committed. Optional photo failure must not
                // cause a duplicate inventory retry.
                runCatching {
                    val savedPath = SessionPhotoStore.savePhoto(context, sessionId, capturedBmp)
                    if (savedPath != null) repository.updatePhotoPath(sessionId, savedPath)
                }
            }
            sessionId
        }

    }
}

/** Acknowledge the committed detector frame, not transient presentation controls.
 * A new frame, failed/reset counter, changed inventory fields or different detector cannot be acknowledged.
 */
internal fun acknowledgeSavedLiveTally(
    flow: MutableStateFlow<LiveScanUiState>,
    saved: LiveScanUiState,
    sessionId: Long
): Boolean {
    val revision = saved.validatedTallyRevision ?: return false
    while (true) {
        val current = flow.value
        if (!current.hasCertifiedTally || current.isSaved ||
            current.validatedTallyRevision != revision ||
            current.validatedDetectorEpoch != saved.validatedDetectorEpoch ||
            current.depthMultiplier != saved.depthMultiplier ||
            current.linkedBarcode != saved.linkedBarcode ||
            current.linkedProductName != saved.linkedProductName ||
            current.linkedBrand != saved.linkedBrand ||
            current.linkedExpectedStock != saved.linkedExpectedStock ||
            current.linkedUnitPrice != saved.linkedUnitPrice) return false
        if (flow.compareAndSet(current, current.copy(isSaved = true, lastSavedSessionId = sessionId))) return true
    }
}

/** Own only the short admission and mutation boundary, not the persistence job. */
internal class LiveInventoryAdmission(private val saving: MutableStateFlow<Boolean>) {
    private val lock = Any()
    fun begin(): Boolean = synchronized(lock) { saving.compareAndSet(false, true) }
    fun edit(action: () -> Unit): Boolean = synchronized(lock) {
        if (saving.value) false else {
            action()
            true
        }
    }
}

/** An epoch mismatch is durable evidence of detector replacement even when
 * the UI never observed readiness false. Never retire a current certification. */
internal fun reconcileCertifiedDetector(state: LiveScanUiState, detectorEpoch: Long?): LiveScanUiState =
    if (state.hasCertifiedTally && !state.isSaved && state.validatedDetectorEpoch != detectorEpoch)
        detachCertifiedTallyOrInvalidate(state)
    else state

/** A replacement also invalidates uncertified WAITING/FAILED tracker IDs.
 * A certified unsaved review is frozen, not converted into a new empty tally.
 */
internal fun reconcileDetectorReplacement(state: LiveScanUiState, detectorEpoch: Long?): LiveScanUiState {
    // A current certification may have been installed after the flow event.
    if (state.hasCertifiedTally && !state.isDetachedReview && state.validatedDetectorEpoch == detectorEpoch) return state
    val retired = detachCertifiedTallyOrInvalidate(state)
    return if (retired.isDetachedReview || detectorEpoch == null) retired
    else retired.copy(frameStatus = LiveFrameStatus.WAITING, frameWidth = 0, frameHeight = 0)
}

/** A detector failure retires inference, not a previously certified review.
 * The frozen snapshot can only be saved locally or explicitly discarded after retry.
 */
internal fun detachCertifiedTallyOrInvalidate(state: LiveScanUiState): LiveScanUiState {
    if (state.isDetachedReview) return state
    if (state.hasCertifiedTally && !state.isSaved) {
        return state.copy(isPaused = true, isDetachedReview = true, lastCapturedBitmap = null)
    }
    return state.copy(frameStatus = LiveFrameStatus.FAILED, validatedDetectorEpoch = null,
        validatedTallyRevision = null, activeDetections = emptyList(), cumulativeTrackCount = 0,
        telemetry = Telemetry(), lastCapturedBitmap = null, isSaved = false, lastSavedSessionId = null)
}
