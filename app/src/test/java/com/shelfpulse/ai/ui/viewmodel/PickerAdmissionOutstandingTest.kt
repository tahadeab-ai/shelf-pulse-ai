package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.ui.screens.SnapCaptureAttempt
import org.junit.Assert.*
import org.junit.Test

class PickerAdmissionOutstandingTest {
    @Test
    fun outstandingLaunchImmediatelyRetiresCameraEligibilityAndRejectsReplacement() {
        val picker = PickerAdmission()
        val camera = SnapCaptureAttempt()
        var captures = 0
        val oldCapture = camera.begin(10) { picker.outstandingId == null }!!
        assertTrue(picker.begin(10, 1))
        val launched = checkNotNull(picker.outstandingId)
        assertFalse(camera.finish(oldCapture) { captures++; true })
        assertEquals(0, captures)
        assertFalse(picker.begin(10, 1))
        assertFalse(picker.begin(10, 2))
        assertEquals(launched, picker.outstandingId)
    }

    @Test
    fun retakeInvalidatesDraftButNotPhysicalPickerUntilExactLateResult() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(10, 1))
        val old = checkNotNull(picker.outstandingId)
        // Retake/new draft cannot replace the outstanding physical launch.
        assertFalse(picker.begin(10, 2))
        assertNull(picker.consume(10, 2, old)) // stale result, exact launch consumed
        assertNull(picker.outstandingId)
        assertTrue(picker.begin(10, 2))
        val fresh = checkNotNull(picker.outstandingId)
        assertNotEquals(old, fresh)
        assertNull(picker.consume(10, 2, old))
        assertEquals(fresh, picker.outstandingId)
        assertEquals(10L, picker.consume(10, 2, fresh))
        assertNull(picker.outstandingId)
    }

    @Test
    fun canceledResultOrRestoredExactLaunchIdConsumesOnlyItsOwnTicket() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(12, 3))
        val restoredId = checkNotNull(picker.outstandingId)
        // A restored screen uses the saved identity, even for a null URI.
        assertEquals(12L, picker.consume(12, 3, restoredId))
        assertNull(picker.outstandingId)
        assertTrue(picker.begin(12, 3))
        val next = checkNotNull(picker.outstandingId)
        assertNull(picker.consume(12, 3, null))
        assertNull(picker.consume(12, 3, restoredId))
        assertEquals(next, picker.outstandingId)
        assertEquals(12L, picker.consume(12, 3, next))
        assertNull(picker.outstandingId)

        // A process-created ViewModel has no old picker authorization.
        val recreated = PickerAdmission()
        assertNull(recreated.consume(12, 3, restoredId))
        assertNull(recreated.outstandingId)
    }

    @Test
    fun launchFailureCancellationIsExactAndDoesNotCancelNewerTicket() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(5, 1))
        val failed = checkNotNull(picker.outstandingId)
        picker.cancel("unrelated")
        assertEquals(failed, picker.outstandingId)
        picker.cancel(failed)
        assertNull(picker.outstandingId)
        assertTrue(picker.begin(5, 1))
        val next = checkNotNull(picker.outstandingId)
        picker.cancel(failed)
        assertEquals(next, picker.outstandingId)
        assertNull(picker.consume(5, 1, failed))
        assertEquals(next, picker.outstandingId)
    }

    @Test
    fun savedDraftCleanupUpdatesExistingTicketWithoutLosingLaunchIdentity() {
        val manual = PickerAdmission()
        assertTrue(manual.begin(7, 7))
        val manualId = checkNotNull(manual.outstandingId)
        manual.afterSavedDraftCleared(7, 8, manualOnly = true)
        assertEquals(manualId, manual.outstandingId)
        assertFalse(manual.begin(8, 8))
        assertEquals(8L, manual.consume(8, 8, manualId))

        val weighted = PickerAdmission()
        assertTrue(weighted.begin(40, 7))
        val weightedId = checkNotNull(weighted.outstandingId)
        weighted.afterSavedDraftCleared(7, 8)
        assertEquals(weightedId, weighted.outstandingId)
        assertEquals(40L, weighted.consume(40, 8, weightedId))
    }
}
