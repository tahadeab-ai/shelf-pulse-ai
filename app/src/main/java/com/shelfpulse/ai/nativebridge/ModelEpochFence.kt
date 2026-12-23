package com.shelfpulse.ai.nativebridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Detector epochs fence untracked inference and media selection; tracked epochs
 * additionally fence shared tracker ownership. A tracker-only reset must not
 * discard a photo or a media picker admitted against the same detector.
 * Retry replaces the JNI detector/tracker; a late call from the old epoch must
 * not run against the replacement, even if it was queued before the failure.
 */
internal class ModelEpochFence {
    private var nextEpoch = 0L
    private val _liveOwner = MutableStateFlow(0L)
    val liveOwner = _liveOwner.asStateFlow()
    // Short admission lock is never held across native inference or model loading.
    private val admissionLock = Any()
    private var transitioning = false
    private var detectorTransitioning = false

    @Volatile
    var detectorCurrent: Long? = null
        private set
    private val _detectorEpochChanges = MutableStateFlow<Long?>(null)
    val detectorEpochChanges = _detectorEpochChanges.asStateFlow()

    @Volatile
    var current: Long? = null
        private set

    @Synchronized
    fun transition(
        replacesTracker: Boolean,
        operation: () -> Boolean,
        publish: (Boolean) -> Unit,
        trackerOnly: Boolean = false
    ): Boolean {
        require(!trackerOnly || replacesTracker)
        val previous = synchronized(admissionLock) {
            transitioning = true
            detectorTransitioning = !trackerOnly
            current
        }
        val loaded = try {
            operation()
        } catch (failure: Throwable) {
            synchronized(admissionLock) {
                current = null
                detectorCurrent = null
                _detectorEpochChanges.value = null
                transitioning = false
                detectorTransitioning = false
            }
            publish(false)
            throw failure
        }
        synchronized(admissionLock) {
            current = if (loaded) {
                if (replacesTracker || previous == null) ++nextEpoch else previous
            } else null
            detectorCurrent = if (loaded) {
                if ((!trackerOnly && replacesTracker) || detectorCurrent == null) ++nextEpoch else detectorCurrent
            } else null
            _detectorEpochChanges.value = detectorCurrent
            transitioning = false
            detectorTransitioning = false
        }
        publish(loaded)
        return loaded
    }

    /** A genuinely new Activity owner must not inherit the prior tracker state.
     * A retained ViewModel does not call this on ordinary configuration recreation.
     */
    @Synchronized
    fun claimFreshOwner(resetTracker: () -> Boolean, publish: (Boolean) -> Unit): Long {
        val owner = synchronized(admissionLock) {
            // Close tracked admission atomically with retirement. Native calls
            // are serialized by the enclosing monitor.
            if (current != null) transitioning = true
            (_liveOwner.value + 1).also { _liveOwner.value = it }
        }
        // If already unavailable, subsequent initialization creates a fresh tracker.
        if (current != null) transition(replacesTracker = true, operation = resetTracker, publish = publish, trackerOnly = true)
        return owner
    }

    fun epochForOwner(owner: Long): Long? = synchronized(admissionLock) {
        current.takeIf { owner == _liveOwner.value && !transitioning }
    }

    /** For short UI state admission only; never invoke JNI or wait for a worker here.
     * Native execution must still revalidate via runIfCurrent.
     */
    fun <T> admitIfCurrent(epoch: Long?, operation: () -> T): T? = synchronized(admissionLock) {
        if (transitioning || epoch == null || current != epoch) null else operation()
    }

    fun <T> admitIfDetectorCurrent(epoch: Long?, operation: () -> T): T? = synchronized(admissionLock) {
        if (detectorTransitioning || epoch == null || detectorCurrent != epoch) null else operation()
    }

    @Synchronized
    fun <T> runIfDetectorCurrent(epoch: Long?, operation: () -> T): T? {
        if (epoch == null || detectorCurrent != epoch) return null
        return operation()
    }

    @Synchronized
    fun <T> runIfCurrent(epoch: Long?, operation: () -> T): T? {
        if (epoch == null || current != epoch) return null
        return operation()
    }
}
