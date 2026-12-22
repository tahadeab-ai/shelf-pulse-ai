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

    fun close() {
        active = false
        clearBinding()
    }
}
