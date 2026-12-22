package com.shelfpulse.ai.ui.viewmodel

import org.junit.Assert.*
import org.junit.Test

class InventoryAdmissionTest {
    @Test fun pausedValidTallyMustBeSavedOrResetBeforeBackendSwitch() {
        val ready = LiveScanUiState(frameStatus = LiveFrameStatus.READY, cumulativeTrackCount = 3)
        assertTrue(ready.canSwitchBackend)
        assertFalse(ready.copy(isPaused = true).canSwitchBackend)
        assertFalse(ready.copy(isPaused = true, cumulativeTrackCount = 0).canSwitchBackend)
        assertTrue(ready.copy(isPaused = true, frameStatus = LiveFrameStatus.WAITING).canSwitchBackend)
        assertTrue(ready.copy(isPaused = true, frameStatus = LiveFrameStatus.FAILED).canSwitchBackend)
    }

    @Test fun retainedPickerTicketIsOneShotAcrossScreenRecreation() {
        val admission = PickerAdmission()
        assertTrue(admission.begin(5, 2))
        assertFalse(admission.begin(5, 2))
        // Same retained owner, new screen: fresh epoch/generation still matches.
        assertEquals(5L, admission.consume(5, 2))
        assertNull(admission.consume(5, 2))
        // A newly created owner (e.g. after process restart) has no ticket.
        assertNull(PickerAdmission().consume(5, 2))
    }

    @Test fun exactSaveCleanupPreservesPendingPickerButNotItsOldModelOrOtherDrafts() {
        val admission = PickerAdmission()
        assertTrue(admission.begin(5, 10))
        admission.afterSavedDraftCleared(10, 11)
        assertEquals(5L, admission.consume(5, 11))
        assertNull(admission.consume(5, 11))

        assertTrue(admission.begin(5, 10))
        admission.afterSavedDraftCleared(10, 11)
        assertNull(admission.consume(6, 11)) // model changed

        assertTrue(admission.begin(5, 12))
        admission.afterSavedDraftCleared(10, 11)
        assertEquals(5L, admission.consume(5, 12)) // newer ticket stays untouched

        assertTrue(admission.begin(5, 10))
        admission.afterSavedDraftCleared(10, 11)
        assertNull(admission.consume(5, 12)) // subsequent reset/replacement still invalidates
    }

    @Test fun staleModelOrDraftNeverAdmitsPickerOutput() {
        val admission = PickerAdmission()
        assertFalse(admission.begin(null, 1))
        assertTrue(admission.begin(5, 1))
        assertNull(admission.consume(6, 1))
        assertTrue(admission.begin(6, 1))
        assertNull(admission.consume(6, 2))
        assertTrue(admission.begin(6, 2))
        admission.cancel()
        assertNull(admission.consume(6, 2))
    }

    @Test fun retiredTallyRequiresCompleteUnsavedResultFromSameDetector() {
        val ready = LiveScanUiState(frameStatus = LiveFrameStatus.READY, isPaused = true,
            validatedDetectorEpoch = 11, validatedTallyRevision = 5, cumulativeTrackCount = 3)
        assertTrue(ready.canSaveRetiredTally(11))
        assertTrue(ready.copy(cumulativeTrackCount = 0).canSaveRetiredTally(11))
        assertFalse(ready.canSaveRetiredTally(12))
        assertFalse(ready.canSaveRetiredTally(null))
        assertTrue(ready.copy(isPaused = false).canSaveRetiredTally(11))
        assertFalse(ready.copy(validatedTallyRevision = null).canSaveRetiredTally(11))
        assertFalse(ready.copy(frameStatus = LiveFrameStatus.FAILED).canSaveRetiredTally(11))
        assertFalse(ready.copy(frameStatus = LiveFrameStatus.WAITING).canSaveRetiredTally(11))
        assertFalse(ready.copy(isSaved = true).canSaveRetiredTally(11))
        assertFalse(ready.copy(validatedDetectorEpoch = null).canSaveRetiredTally(11))
    }
    @Test fun committedTallyAcknowledgesPresentationChangesButNotNewFrame() {
        val saved = LiveScanUiState(frameStatus = LiveFrameStatus.READY,
            validatedDetectorEpoch = 11, validatedTallyRevision = 5, isPaused = true)
        val changedTorch = saved.copy(isTorchOn = true)
        val flow = kotlinx.coroutines.flow.MutableStateFlow(changedTorch)
        assertTrue(acknowledgeSavedLiveTally(flow, saved, 7))
        assertEquals(changedTorch.copy(isSaved = true, lastSavedSessionId = 7), flow.value)
        assertFalse(acknowledgeSavedLiveTally(flow, saved, 8))
        val later = saved.copy(validatedTallyRevision = 6)
        flow.value = later
        assertFalse(acknowledgeSavedLiveTally(flow, saved, 7))
        assertEquals(later, flow.value)
        flow.value = saved.copy(frameStatus = LiveFrameStatus.FAILED)
        assertFalse(acknowledgeSavedLiveTally(flow, saved, 7))
        flow.value = saved.copy(validatedDetectorEpoch = 12)
        assertFalse(acknowledgeSavedLiveTally(flow, saved, 7))
    }
}
