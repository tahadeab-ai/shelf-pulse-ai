package com.shelfpulse.ai

import com.shelfpulse.ai.ui.components.BarcodeCameraLease
import org.junit.Assert.*
import org.junit.Test

class BarcodeCameraLeaseTest {
    @Test fun lateProviderCannotBindAfterToggleOrDismiss() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        owner.retireCurrent()
        assertFalse(token.active)
        assertFalse(owner.admit(token, true, { fail("Detached unowned use cases") }, { fail("Provider bound after disposal") }))
        assertFalse(owner.consume(token, true) { fail("Accepted stale frame") })
    }

    @Test fun permissionDeniedBeforeProviderReadinessDoesNotBind() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        assertFalse(owner.admit(token, false, { fail("Detached unbound use cases") }, { fail("Bound with denied permission") }))
        assertFalse(token.active)
        assertFalse(owner.isCurrent(token))
    }

    @Test fun pendingProviderCannotDeliverResultBeforeAdmission() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        assertFalse(owner.consume(token, true) { fail("Accepted pending provider result") })
        assertTrue(token.active)
    }

    @Test fun staleViewReleaseCannotDetachNewGeneration() {
        val owner = BarcodeCameraLease()
        val first = owner.begin()
        var firstDetach = 0
        var secondDetach = 0
        assertTrue(owner.admit(first, true, { assertFalse(first.active); firstDetach++ }, {}))
        val second = owner.begin()
        assertEquals(1, firstDetach)
        assertTrue(owner.admit(second, true, { assertFalse(second.active); secondDetach++ }, {}))
        owner.retire(first)
        assertTrue(second.active)
        assertEquals(0, secondDetach)
        assertFalse(owner.admit(first, true, { fail("Stale detach") }, { fail("Stale bind") }))
        owner.retireCurrent()
        owner.retire(second)
        assertEquals(1, secondDetach)
    }

    @Test fun successfulResultRetiresBeforeMutationAndCanOnlyBeConsumedOnce() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        val order = mutableListOf<String>()
        assertTrue(owner.admit(token, true, {
            assertFalse(token.active)
            order.add("detach")
        }, { order.add("bind") }))
        assertTrue(owner.consume(token, true) {
            assertFalse(token.active)
            order.add("accept")
        })
        assertFalse(owner.consume(token, true) { fail("Duplicate frame accepted") })
        assertEquals(listOf("bind", "detach", "accept"), order)
    }

    @Test fun permissionRevocationRejectsAlreadyQueuedFrameAndReleasesBinding() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        var releases = 0
        assertTrue(owner.admit(token, true, { releases++ }, {}))
        assertFalse(owner.consume(token, false) { fail("Denied frame accepted") })
        assertFalse(token.active)
        assertEquals(1, releases)
        owner.retireCurrent()
        assertEquals(1, releases)
    }

    @Test fun bindFailureRetiresOnlyThatGenerationAndPropagates() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        var releases = 0
        val failure = IllegalStateException("binding failed")
        try {
            owner.admit(token, true, { assertFalse(token.active); releases++ }, { throw failure })
            fail("Expected binding failure")
        } catch (caught: IllegalStateException) {
            assertSame(failure, caught)
        }
        assertEquals(1, releases)
        assertFalse(owner.consume(token, true) { fail("Failed scanner delivered a result") })
        val newer = owner.begin()
        assertTrue(owner.admit(newer, true, {}, {}))
        assertTrue(owner.isCurrent(newer))
    }

    @Test fun repeatedProviderCallbackCannotReplaceCleanup() {
        val owner = BarcodeCameraLease()
        val token = owner.begin()
        var released = 0
        assertTrue(owner.admit(token, true, { released++ }, {}))
        assertFalse(owner.admit(token, true, { fail("Replaced release") }, { fail("Duplicate provider bound") }))
        owner.retire(token)
        assertEquals(1, released)
    }
}
