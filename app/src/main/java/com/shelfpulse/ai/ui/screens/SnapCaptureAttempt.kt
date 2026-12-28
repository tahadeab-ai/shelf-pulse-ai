package com.shelfpulse.ai.ui.screens

/** Main-thread ownership of one submitted Snap photo, separate from camera binding. */
internal class SnapCaptureAttempt {
    internal class Token internal constructor(
        val ticket: Long,
        internal val eligible: () -> Boolean
    )

    private var pending: Token? = null
    val hasPending: Boolean get() = pending != null

    fun begin(ticket: Long, eligible: () -> Boolean): Token? {
        retireIneligible()
        if (pending != null || !eligible()) return null
        return Token(ticket, eligible).also { pending = it }
    }

    fun retireCurrent() {
        pending = null
    }

    fun retireIneligible(): Boolean {
        if (pending?.eligible?.invoke() != false) return false
        pending = null
        return true
    }

    /** Consume exactly once, before any terminal effect; stale callbacks cannot clear newer work. */
    fun finish(token: Token, complete: () -> Boolean): Boolean {
        if (pending !== token) return false
        pending = null
        return token.eligible() && complete()
    }
}

/** A submission can fail synchronously before CameraX can deliver a callback. */
internal fun submitSnapCapture(submit: () -> Unit, failed: () -> Unit) {
    try {
        submit()
    } catch (failure: Exception) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        failed()
    }
}

/**
 * Decode and transform an owned proxy's photo on its callback executor. Return
 * only a fully decoded photo after successful proxy close. Ordinary failures
 * are represented as null; fatal errors still propagate after owned cleanup.
 * The caller owns a non-null return value. The recycler must not throw.
 */
internal fun <T : Any> decodeSnapCapture(
    read: () -> T?,
    transform: (T) -> T,
    close: () -> Unit,
    recycle: (T) -> Unit
): T? {
    var raw: T? = null
    var result: T? = null
    var decoded = false
    var closed = false
    try {
        try {
            raw = read()
            result = raw?.let(transform)
            decoded = true
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
        }
    } finally {
        try {
            close()
            closed = true
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            // A close failure invalidates an otherwise successful decode.
            if (raw != null && (raw !== result || !decoded || !closed)) recycle(raw)
            if ((!decoded || !closed) && result != null && result !== raw) recycle(result)
        }
    }
    return if (decoded && closed) result else null
}
