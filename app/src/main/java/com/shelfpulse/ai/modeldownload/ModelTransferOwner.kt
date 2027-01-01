package com.shelfpulse.ai.modeldownload

/**
 * Cooperative owner fence for one catalog check. It tracks the actual
 * active connection close, callback registration and worker completion.
 * An unknown close/unregister/worker state is not settlement and blocks
 * new admission. No guarantee that an OS socket obeys a disconnect.
 */
internal class ModelTransferOwner(private val launchDisconnect: (() -> Unit) -> Unit) {
    enum class StopReason { CANCELLED, DEADLINE, ROUTE_LOST }
    internal class Connection internal constructor(internal val owner: ModelTransferOwner, internal val disconnect: () -> Unit) {
        internal var started = false
        internal var closed = false
    }

    private val monitor = Any()
    private var stopped: StopReason? = null
    private var uncertain = false
    private var connection: Connection? = null
    private var callbackPending = false
    private var workerFinished = false
    private var callerFinished = false

    fun reason(): StopReason? = synchronized(monitor) { stopped }
    fun permitted(): Boolean = synchronized(monitor) { stopped == null && !uncertain }
    fun guard() { check(permitted()) { "Model transfer ownership stopped" } }
    fun beforeOpen() = synchronized(monitor) {
        check(stopped == null && !uncertain && connection == null && !workerFinished)
    }
    fun markUncertain() = synchronized(monitor) { uncertain = true }

    fun beginCallback() = synchronized(monitor) {
        check(!callbackPending && stopped == null && !uncertain)
        callbackPending = true
    }
    fun endCallback(confirmed: Boolean) = synchronized(monitor) {
        if (!callbackPending || !confirmed) uncertain = true
        if (confirmed) callbackPending = false
    }

    // The exact new connection object is retained before it is configured
    // or asked for status/body. If stop raced acquisition, close that object
    // asynchronously and let the worker guard prevent dispatch.
    fun attach(disconnect: () -> Unit): Connection {
        val token = Connection(this, disconnect)
        val stopNow = synchronized(monitor) {
            check(connection == null && !workerFinished && !uncertain)
            connection = token
            stopped != null
        }
        if (stopNow) scheduleClose(token)
        return token
    }

    fun stop(reason: StopReason) {
        val token = synchronized(monitor) {
            if (stopped == null) stopped = reason
            connection
        }
        if (token != null) scheduleClose(token)
    }

    private fun claimClose(token: Connection): Boolean = synchronized(monitor) {
        if (connection !== token || token.started) false
        else { token.started = true; true }
    }
    private fun closeExact(token: Connection): Boolean {
        val closed = try { token.disconnect(); true } catch (_: Throwable) { false }
        synchronized(monitor) {
            if (connection !== token || !closed) uncertain = true
            else { token.closed = true; connection = null }
        }
        return closed
    }
    private fun scheduleClose(token: Connection) {
        if (!claimClose(token)) return
        try { launchDisconnect { closeExact(token) } }
        catch (_: Throwable) { synchronized(monitor) { uncertain = true } }
    }

    // Normal sequential transfer closure; on a concurrent stop the
    // asynchronous closer owns this exact token, not a second disconnect.
    fun closeOnWorker(token: Connection): Boolean {
        if (claimClose(token)) return closeExact(token)
        return synchronized(monitor) { token.owner === this && token.closed && connection == null && !uncertain }
    }

    fun workerDone() = synchronized(monitor) { workerFinished = true }
    fun callerDone() = synchronized(monitor) { callerFinished = true }
    fun settled(): Boolean = synchronized(monitor) {
        workerFinished && !callbackPending && connection == null && !uncertain
    }
    fun canAccept(): Boolean = synchronized(monitor) {
        workerFinished && !callbackPending && connection == null && !uncertain && stopped == null
    }
    fun canRelease(): Boolean = synchronized(monitor) {
        callerFinished && workerFinished && !callbackPending && connection == null && !uncertain
    }
}

/** Strict pure route predicate, projected by Android's public capabilities. */
internal object StrictModelWifi {
    fun admits(transports: Set<Int>, wifiTransport: Int, validated: Boolean,
        unmetered: Boolean, notVpn: Boolean, internet: Boolean): Boolean =
        transports == setOf(wifiTransport) && validated && unmetered && notVpn && internet
}
