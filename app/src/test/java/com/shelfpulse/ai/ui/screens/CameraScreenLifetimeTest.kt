package com.shelfpulse.ai.ui.screens

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask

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
    @Test
    fun alreadyFailedProviderFutureCannotPublishControlsAndReportsUnavailableOnce() {
        val lifetime = CameraScreenLifetime()
        var detached = 0
        var unavailable = 0
        val published = mutableListOf<String>()
        val token = lifetime.beginBinding { detached++ }!!
        val future = FutureTask<String> { throw IllegalStateException("synthetic unavailable provider") }
        future.run() // the Main-thread listener receives an already completed future
        assertTrue(future.isDone)
        assertFalse(lifetime.completeBinding(token, { true }, { future.get() },
            { published.add(it) }, { unavailable++ }))
        assertFalse(token.active)
        assertTrue(published.isEmpty())
        assertEquals(1, detached)
        assertEquals(1, unavailable)
        lifetime.failBinding(token, { true }) { unavailable++ }
        assertEquals(1, unavailable)
        assertEquals(1, detached)
    }

    @Test
    fun failedBindRetiresOwnedUseCasesAndFreshSuccessPublishesOnlyOnce() {
        val lifetime = CameraScreenLifetime()
        val detached = mutableListOf<String>()
        var unavailable = 0
        val published = mutableListOf<String>()
        val failed = lifetime.beginBinding { detached.add("failed") }!!
        assertFalse(lifetime.completeBinding<String>(failed, { true }, {
            throw IllegalArgumentException("synthetic bind failure")
        }, { published.add(it) }, { unavailable++ }))
        assertEquals(listOf("failed"), detached)
        assertEquals(1, unavailable)
        assertTrue(published.isEmpty())

        val fresh = lifetime.beginBinding { detached.add("fresh") }!!
        assertTrue(lifetime.completeBinding(fresh, { true }, { "bound controls" },
            { published.add(it) }, { unavailable++ }))
        assertFalse(lifetime.completeBinding(fresh, { true }, { error("duplicate callback bound twice") },
            { published.add(it) }, { unavailable++ }))
        lifetime.failBinding(failed, { true }) { error("stale callback reported an error") }
        lifetime.failBinding(fresh, { true }) { error("published binding failed twice") }
        assertTrue(fresh.active)
        assertEquals(listOf("bound controls"), published)
        assertEquals(listOf("failed"), detached)
        lifetime.close()
        assertEquals(listOf("failed", "fresh"), detached)
    }

    @Test
    fun permissionOrOwnerRetirementBeforeAndDuringBindCannotPublishOrSignalError() {
        val lifetime = CameraScreenLifetime()
        var permitted = false
        var unavailable = 0
        var detached = 0
        var published = 0
        val before = lifetime.beginBinding { detached++ }!!
        assertFalse(lifetime.completeBinding<String>(before, { permitted }, { error("no permission") },
            { published++ }, { unavailable++ }))
        assertFalse(before.active)
        permitted = true
        val during = lifetime.beginBinding { detached++ }!!
        assertFalse(lifetime.completeBinding(during, { permitted }, {
            permitted = false
            "bound then revoked"
        }, { published++ }, { unavailable++ }))
        assertFalse(during.active)

        permitted = true
        val stale = lifetime.beginBinding { detached++ }!!
        val newer = lifetime.beginBinding { detached++ }!!
        assertFalse(lifetime.completeBinding<String>(stale, { true }, { error("retired callback") },
            { published++ }, { unavailable++ }))
        lifetime.failBinding(stale, { true }) { unavailable++ }
        assertTrue(newer.active)
        assertEquals(0, published)
        assertEquals(0, unavailable)
        assertEquals(3, detached)
        lifetime.close()
        assertEquals(4, detached)
    }

    @Test
    fun synchronousSetupFailureAndInterruptedCompletionAreRecoverableNotFatal() {
        val lifetime = CameraScreenLifetime()
        var detached = 0
        var unavailable = 0
        val setup = lifetime.beginBinding { detached++ }!!
        lifetime.failBinding(setup, { true }) { unavailable++ }
        assertFalse(setup.active)
        val pending = lifetime.beginBinding { detached++ }!!
        try {
            assertFalse(lifetime.completeBinding<String>(pending, { true }, {
                throw InterruptedException("synthetic completed future")
            }, { error("interrupted provider published controls") }, { unavailable++ }))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(pending.active)
        assertEquals(2, detached)
        assertEquals(2, unavailable)
    }

}
