package com.shelfpulse.ai.ui.components

/**
 * Main-thread ownership of one barcode mini-scanner request, including the pending
 * provider future. The analyzer may only read [Token.active] from its executor.
 * Retirement invalidates the token before detaching exactly its own use cases.
 */
internal class BarcodeCameraLease {
    internal class Token {
        @Volatile
        var active: Boolean = true
            internal set
    }

    private data class Binding(val token: Token, var detach: (() -> Unit)? = null)
    private var current: Binding? = null

    fun begin(): Token {
        retireCurrent()
        return Token().also { current = Binding(it) }
    }

    fun isCurrent(token: Token): Boolean = token.active && current?.token === token

    /**
     * Admission, detach registration and bind are serialized on Main. A late
     * provider result cannot install a binding after its view has retired.
     */
    fun admit(token: Token, permitted: Boolean, detach: () -> Unit, bind: () -> Unit): Boolean {
        if (!isCurrent(token)) return false
        if (!permitted) {
            retire(token)
            return false
        }
        val owned = checkNotNull(current)
        if (owned.detach != null) return false
        owned.detach = detach
        try {
            bind()
        } catch (failure: Exception) {
            retire(token)
            throw failure
        }
        return isCurrent(token)
    }

    /** A stale binder or view disposer must never retire a newer request. */
    fun retire(token: Token) {
        val old = current ?: return
        if (old.token !== token) return
        current = null
        old.token.active = false
        old.detach?.invoke()
    }

    fun retireCurrent() {
        current?.token?.let(::retire)
    }

    /** Main-thread, single-use result acceptance after checking live permission. */
    fun consume(token: Token, permitted: Boolean, accept: () -> Unit): Boolean {
        if (!isCurrent(token)) return false
        if (!permitted) {
            retire(token)
            return false
        }
        // An asynchronous provider request that has not bound yet is not a result owner.
        if (current?.detach == null) return false
        retire(token)
        accept()
        return true
    }
}
