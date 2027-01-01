package com.shelfpulse.ai.nativebridge

import android.graphics.Bitmap
import android.util.Log
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.Telemetry
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class ShelfPulseNativeEngine internal constructor(
    nativeRequested: Boolean,
    loadNative: () -> Unit
) {
    // Manual-only and dormant downloadable-engine profiles may compile
    // the library, but cannot load or dispatch the legacy native path.
    // A future exact downloaded-pair + smoke admission is separate;
    // an internal caller cannot override the build profile.
    private val nativeEnabled = nativeRequested && ModelBuildProfile.current.permitsLegacyNativeDispatch

    constructor() : this(true, { nativeLibraryInitialization })

    init {
        if (nativeEnabled) loadNative()
    }

    companion object {
        private const val TAG = "ShelfPulseNative"

        // Keep weighted builds' process-wide one-time initialization behavior.
        // Manual-only construction never evaluates this lazy initializer.
        private val nativeLibraryInitialization: Unit by lazy {
            try {
                System.loadLibrary("_shelfpulse_native")
                Log.i(TAG, "Successfully loaded lib_shelfpulse_native.so")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load lib_shelfpulse_native.so", e)
            }
            Unit
        }
    }

    private external fun nativeInit(paramPath: String, binPath: String, useGpu: Boolean): Boolean
    private external fun nativeSetBackend(useGpu: Boolean): Boolean
    private external fun nativeDetectBitmap(
        bitmap: Bitmap,
        confThresh: Float,
        nmsThresh: Float,
        enableTracking: Boolean,
        targetSize: Int
    ): FloatArray?

    private external fun nativeDetectBitmapTiled(
        bitmap: Bitmap,
        confThresh: Float,
        nmsThresh: Float,
        overlapRatio: Float,
        gridSize: Int
    ): FloatArray?

    private external fun nativeDetectRgba(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        confThresh: Float,
        nmsThresh: Float,
        enableTracking: Boolean,
        targetSize: Int
    ): FloatArray?

    private external fun nativeDetectYuv(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotationDegrees: Int,
        confThresh: Float,
        nmsThresh: Float,
        enableTracking: Boolean
    ): FloatArray

    private external fun nativeResetTracker()
    private external fun nativeRelease()

    private val epochFence = ModelEpochFence()
    private val _modelReady = MutableStateFlow(false)
    val modelReady = _modelReady.asStateFlow()

    internal fun modelEpoch(): Long? = epochFence.current

    internal fun detectorEpoch(): Long? = epochFence.detectorCurrent
    internal val detectorEpochChanges get() = epochFence.detectorEpochChanges
    internal val trackedEpochChanges get() = epochFence.trackedEpochChanges
    internal val activeVideoTrackerEpoch get() = epochFence.activeVideoEpoch

    internal fun <T> runForDetectorEpoch(epoch: Long?, operation: () -> T): T? =
        epochFence.runIfDetectorCurrent(epoch, operation)

    internal fun <T> admitForDetectorEpoch(epoch: Long?, operation: () -> T): T? =
        epochFence.admitIfDetectorCurrent(epoch, operation)

    internal fun <T> runForModelEpoch(epoch: Long?, operation: () -> T): T? =
        epochFence.runIfCurrent(epoch, operation)

    internal fun <T> admitForModelEpoch(epoch: Long?, operation: () -> T): T? =
        epochFence.admitIfCurrent(epoch, operation)

    fun initialize(paramPath: String, binPath: String, useGpu: Boolean): Boolean =
        epochFence.transition(replacesTracker = true, operation = {
            if (!nativeEnabled) return@transition false
            try {
                nativeInit(paramPath, binPath, useGpu)
            } catch (t: Throwable) {
                Log.e(TAG, "nativeInit exception", t)
                false
            }
        }, publish = { _modelReady.value = it })

    fun setBackend(useGpu: Boolean): Boolean =
        epochFence.transition(replacesTracker = false, operation = {
            if (!nativeEnabled) return@transition false
            try {
                nativeSetBackend(useGpu)
            } catch (t: Throwable) {
                Log.e(TAG, "nativeSetBackend exception", t)
                false
            }
        }, publish = { _modelReady.value = it })

    internal fun detectBitmapOrNull(
        bitmap: Bitmap,
        confThresh: Float,
        nmsThresh: Float,
        enableTracking: Boolean = false,
        targetSize: Int = 640
    ): Pair<List<DetectionResult>, Telemetry>? =
        if (nativeEnabled) parseCompleteOutput(nativeDetectBitmap(bitmap, confThresh, nmsThresh, enableTracking, targetSize))
        else null

    fun detectBitmapTiled(
        bitmap: Bitmap,
        confThresh: Float = 0.40f,
        nmsThresh: Float = 0.45f,
        overlapRatio: Float = 0.20f,
        gridSize: Int = 2
    ): Pair<List<DetectionResult>, Telemetry>? =
        if (nativeEnabled) parseCompleteOutput(nativeDetectBitmapTiled(bitmap, confThresh, nmsThresh, overlapRatio, gridSize))
        else null

    fun detectRgba(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        confThresh: Float = 0.40f,
        nmsThresh: Float = 0.45f,
        enableTracking: Boolean = true,
        targetSize: Int = 320
    ): Pair<List<DetectionResult>, Telemetry>? {
        if (!nativeEnabled) return null
        val rawArray = nativeDetectRgba(
            rgbaBuffer,
            width, height,
            rowStride,
            rotationDegrees,
            confThresh, nmsThresh,
            enableTracking,
            targetSize
        )
        return parseCompleteOutput(rawArray)
    }

    private fun parseCompleteOutput(raw: FloatArray?): Pair<List<DetectionResult>, Telemetry>? =
        if (raw != null && isCompleteLiveRgbaPacket(raw)) parseRawOutput(raw) else null

    fun detectYuv(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotationDegrees: Int,
        confThresh: Float = 0.40f,
        nmsThresh: Float = 0.45f,
        enableTracking: Boolean = true
    ): Pair<List<DetectionResult>, Telemetry> {
        // The legacy YUV API has a non-null result type. Reject unavailable
        // inference explicitly instead of returning a valid-looking zero count.
        check(nativeEnabled) { "AI inference unavailable in manual-only mode" }
        val rawArray = nativeDetectYuv(
            yBuffer, uBuffer, vBuffer,
            width, height,
            yRowStride, uvRowStride, uvPixelStride,
            rotationDegrees,
            confThresh, nmsThresh, enableTracking
        )
        return parseRawOutput(rawArray)
    }

    internal val liveOwnerChanges get() = epochFence.liveOwner

    internal fun modelEpochForLiveOwner(owner: Long): Long? = epochFence.epochForOwner(owner)

    private fun resetTrackerForOwner(): Boolean = if (!nativeEnabled) false else try {
        nativeResetTracker()
        true
    } catch (t: Throwable) {
        Log.e(TAG, "Unable to initialize tracker for new owner", t)
        false
    }

    internal fun claimFreshLiveOwner(): Long =
        epochFence.claimFreshOwner(resetTracker = ::resetTrackerForOwner, publish = { _modelReady.value = it })

    internal fun claimFreshLiveOwner(expectedDetector: Long?, admit: () -> Boolean): Long? =
        claimFreshLiveOwner(expectedDetector, admit, {})

    internal fun claimFreshLiveOwner(
        expectedDetector: Long?, admit: () -> Boolean, onVideoBusy: () -> Unit
    ): Long? = epochFence.claimLiveTracker(
        expectedDetector, ::resetTrackerForOwner, publish = { _modelReady.value = it },
        admit = admit, onVideoBusy = onVideoBusy
    )

    internal fun claimVideoTracker(expectedDetector: Long?, admit: () -> Boolean): Long? =
        epochFence.claimVideoTracker(expectedDetector, ::resetTrackerForOwner, publish = { _modelReady.value = it }, admit = admit)

    internal fun releaseVideoTracker(epoch: Long) = epochFence.releaseVideoTracker(epoch)

    internal fun retireVideoTracker(epoch: Long) = epochFence.retireVideoTracker(epoch)

    fun resetTracker() {
        if (!nativeEnabled) return
        try {
            nativeResetTracker()
        } catch (t: Throwable) {
            Log.e(TAG, "nativeResetTracker exception", t)
        }
    }

    fun release() {
        epochFence.transition(replacesTracker = true, operation = {
            if (!nativeEnabled) return@transition false
            try {
                nativeRelease()
            } catch (t: Throwable) {
                Log.e(TAG, "nativeRelease exception", t)
            }
            false
        }, publish = { _modelReady.value = it })
    }

    private fun parseRawOutput(rawArray: FloatArray?): Pair<List<DetectionResult>, Telemetry> {
        if (rawArray == null || rawArray.size < 3) {
            return Pair(emptyList(), Telemetry())
        }

        val numDets = rawArray[0].toInt()
        val totalMs = rawArray[1]
        val isGpu = rawArray[2] > 0.5f

        val hasExtendedV2Timings = rawArray.size >= 10
        val hasExtendedTimings = rawArray.size >= 6

        val prepMs = if (hasExtendedTimings) rawArray[3] else 0f
        val inferMs = if (hasExtendedTimings) rawArray[4] else totalMs
        val trkMs = if (hasExtendedTimings) rawArray[5] else 0f
        val nmsMs = if (hasExtendedV2Timings) rawArray[6] else 0f
        val tileCount = if (hasExtendedV2Timings) rawArray[7].toInt() else 1
        val rawBoxCount = if (hasExtendedV2Timings) rawArray[8].toInt() else numDets
        val mergedBoxCount = if (hasExtendedV2Timings) rawArray[9].toInt() else numDets

        val detHeaderSize = when {
            hasExtendedV2Timings -> 10
            hasExtendedTimings -> 6
            else -> 3
        }

        val fps = if (totalMs > 0f) (1000f / totalMs).coerceAtMost(120f) else 0f
        val telemetry = Telemetry(
            fps = fps,
            inferenceLatencyMs = inferMs,
            preprocessMs = prepMs,
            trackMs = trkMs,
            nmsMs = nmsMs,
            totalLatencyMs = totalMs,
            isVulkanActive = isGpu,
            tileCount = tileCount,
            rawBoxCount = rawBoxCount,
            mergedBoxCount = mergedBoxCount
        )

        val detections = ArrayList<DetectionResult>(numDets)
        for (i in 0 until numDets) {
            val offset = detHeaderSize + i * 7
            if (offset + 6 < rawArray.size) {
                val x1 = rawArray[offset + 0]
                val y1 = rawArray[offset + 1]
                val x2 = rawArray[offset + 2]
                val y2 = rawArray[offset + 3]
                val score = rawArray[offset + 4]
                val classId = rawArray[offset + 5].toInt()
                val trackId = rawArray[offset + 6].toInt()

                detections.add(
                    DetectionResult(
                        x1 = x1,
                        y1 = y1,
                        x2 = x2,
                        y2 = y2,
                        score = score,
                        classId = classId,
                        trackId = trackId
                    )
                )
            }
        }

        return Pair(detections, telemetry)
    }
}
