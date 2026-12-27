package com.shelfpulse.ai.ui.screens

/**
 * Main-thread owner of one screen's camera use cases. Tokens are readable by
 * the analyzer executor so queued frames stop when a binding is retired.
 */
internal class CameraScreenLifetime {
    internal class Token {
        @Volatile
        var active: Boolean = true
            internal set
        // Main-thread only. One provider result can complete this token.
        internal var completionStarted = false
        internal var published = false
    }

    @Volatile
    var active: Boolean = true
        private set

    private var binding: Pair<Token, () -> Unit>? = null

    fun beginBinding(detach: () -> Unit): Token? {
        if (!active) return null
        clearBinding()
        return Token().also { binding = it to detach }
    }

    fun clearBinding() {
        val old = binding ?: return
        binding = null
        old.first.active = false
        old.second()
    }

    fun isCurrent(token: Token): Boolean = active && token.active && binding?.first === token

    /** A pending callback must never detach a newer screen binding. */
    private fun retire(token: Token) {
        if (isCurrent(token)) clearBinding()
    }

    /** Recheck both ownership and permission immediately before a bind. */
    fun admitBinding(token: Token, permitted: () -> Boolean): Boolean {
        if (!isCurrent(token)) return false
        if (!permitted()) {
            retire(token)
            return false
        }
        return true
    }

    /** Report only the failure of the currently owned, still permitted request. */
    fun failBinding(token: Token, permitted: () -> Boolean, onUnavailable: () -> Unit) {
        if (!isCurrent(token) || token.published) return
        retire(token)
        if (active && binding == null && permitted()) onUnavailable()
    }

    /**
     * The provider future listener is already complete when this runs on Main.
     * Ordinary provider/build/bind errors retire only this request. Publish
     * usable camera controls only after the whole bind and a fresh admission.
     * Null means a deliberately abandoned attempt, not a camera failure.
     */
    fun <T : Any> completeBinding(
        token: Token,
        permitted: () -> Boolean,
        bind: () -> T?,
        publish: (T) -> Unit,
        onUnavailable: () -> Unit
    ): Boolean {
        if (!isCurrent(token) || token.completionStarted || !admitBinding(token, permitted)) return false
        token.completionStarted = true
        val result = try {
            bind()
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            failBinding(token, permitted, onUnavailable)
            return false
        }
        if (result == null) {
            retire(token)
            return false
        }
        if (!admitBinding(token, permitted)) return false
        token.published = true
        publish(result)
        return true
    }

    /** Invoke only on Main, together with disposal and the ViewModel epoch check. */
    fun acceptCapture(isCurrentBinding: Boolean, accept: () -> Boolean): Boolean =
        active && isCurrentBinding && accept()

    fun close() {
        active = false
        clearBinding()
    }
}
