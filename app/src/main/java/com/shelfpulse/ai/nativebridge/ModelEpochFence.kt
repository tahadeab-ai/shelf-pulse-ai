package com.shelfpulse.ai.nativebridge

/**
 * Native inference and tracker mutations belong to one loaded model epoch.
 * Retry replaces the JNI detector/tracker; a late call from the old epoch must
 * not run against the replacement, even if it was queued before the failure.
 */
internal class ModelEpochFence {
    private var nextEpoch = 0L

    @Volatile
    var current: Long? = null
        private set

    @Synchronized
    fun transition(replacesTracker: Boolean, operation: () -> Boolean, publish: (Boolean) -> Unit): Boolean {
        val previous = current
        val loaded = try {
            operation()
        } catch (failure: Throwable) {
            current = null
            publish(false)
            throw failure
        }
        current = if (loaded) {
            if (replacesTracker || previous == null) ++nextEpoch else previous
        } else null
        publish(loaded)
        return loaded
    }

    @Synchronized
    fun <T> runIfCurrent(epoch: Long?, operation: () -> T): T? {
        if (epoch == null || current != epoch) return null
        return operation()
    }
}
