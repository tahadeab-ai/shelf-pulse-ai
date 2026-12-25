package com.shelfpulse.ai.nativebridge

/** Exact lease ownership independent of the worker's media lifetime.
 * Never perform native work while holding this short monitor. */
internal class VideoLeaseAdmission {
    private var claimed = false
    private var cancelled = false
    private var finished = false
    private var epoch: Long? = null

    @Synchronized
    fun tryClaim(): Boolean {
        if (cancelled || claimed) return false
        claimed = true
        return true
    }

    @Synchronized
    fun publish(leasedEpoch: Long): Boolean {
        check(claimed && epoch == null)
        epoch = leasedEpoch
        return !cancelled
    }

    /** A null result means a late publisher must retire its own epoch. */
    @Synchronized
    fun cancel(): Long? {
        if (cancelled || finished) return null
        cancelled = true
        return epoch
    }

    /** Native-start linearization; call inside the native monitor immediately
     * before inference. Cancellation after this check drains that admitted call. */
    @Synchronized
    fun active(leasedEpoch: Long): Boolean =
        claimed && !cancelled && !finished && epoch == leasedEpoch

    @Synchronized
    fun finish(): Boolean {
        finished = true
        return cancelled
    }
}
