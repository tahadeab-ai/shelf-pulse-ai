package com.shelfpulse.ai.nativebridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Native inference and tracker mutations belong to one loaded model epoch.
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

    @Volatile
    var current: Long? = null
        private set

    @Synchronized
    fun transition(replacesTracker: Boolean, operation: () -> Boolean, publish: (Boolean) -> Unit): Boolean {
        val previous = synchronized(admissionLock) {
            transitioning = true
            current
        }
        val loaded = try {
            operation()
        } catch (failure: Throwable) {
            synchronized(admissionLock) {
                current = null
                transitioning = false
            }
            publish(false)
            throw failure
        }
        synchronized(admissionLock) {
            current = if (loaded) {
                if (replacesTracker || previous == null) ++nextEpoch else previous
            } else null
            transitioning = false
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
            (_liveOwner.value + 1).also { _liveOwner.value = it }
        }
        // If already unavailable, subsequent initialization creates a fresh tracker.
        if (current != null) transition(replacesTracker = true, operation = resetTracker, publish = publish)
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

    @Synchronized
    fun <T> runIfCurrent(epoch: Long?, operation: () -> T): T? {
        if (epoch == null || current != epoch) return null
        return operation()
    }
}
