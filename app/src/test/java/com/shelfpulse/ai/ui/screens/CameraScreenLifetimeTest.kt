package com.shelfpulse.ai.ui.screens

import org.junit.Assert.*
import org.junit.Test

class CameraScreenLifetimeTest {
    @Test
    fun replacingBindingRetiresQueuedFramesAndDetachesOnlyOwnedUseCases() {
        val lifetime = CameraScreenLifetime()
        val detached = mutableListOf<String>()
        val first = lifetime.beginBinding { detached.add("first") }!!
        val second = lifetime.beginBinding { detached.add("second") }!!
        assertFalse(first.active)
        assertTrue(second.active)
        assertEquals(listOf("first"), detached)
        lifetime.close()
        assertFalse(second.active)
        assertFalse(lifetime.active)
        assertEquals(listOf("first", "second"), detached)
        assertNull(lifetime.beginBinding { error("late provider must not bind") })
        lifetime.close()
        assertEquals(listOf("first", "second"), detached)
    }

    @Test
    fun temporaryUnbindAllowsFreshBindingButNotOldAnalyzer() {
        val lifetime = CameraScreenLifetime()
        val first = lifetime.beginBinding {}!!
        lifetime.clearBinding()
        assertFalse(first.active)
        assertTrue(lifetime.active)
        val fresh = lifetime.beginBinding {}!!
        assertTrue(fresh.active)
    }
    @Test
    fun captureAcceptanceDoesNotInvokeRetiredScreenOrBinding() {
        val lifetime = CameraScreenLifetime()
        var accepted = 0
        assertFalse(lifetime.acceptCapture(false) { accepted++; true })
        assertTrue(lifetime.acceptCapture(true) { accepted++; true })
        lifetime.close()
        assertFalse(lifetime.acceptCapture(true) { accepted++; true })
        assertEquals(1, accepted)
    }
}
