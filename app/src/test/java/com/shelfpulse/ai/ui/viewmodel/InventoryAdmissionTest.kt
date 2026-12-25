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
    @Test fun committedTallyCannotAcknowledgeChangedInventoryFields() {
        val saved = LiveScanUiState(frameStatus = LiveFrameStatus.READY,
            validatedDetectorEpoch = 11, validatedTallyRevision = 5, isPaused = true,
            cumulativeTrackCount = 3, depthMultiplier = 1, linkedBarcode = "synthetic",
            linkedProductName = "Original", linkedBrand = "Brand", linkedExpectedStock = 3,
            linkedUnitPrice = 1.0)
        val changes = listOf(
            saved.copy(depthMultiplier = 2),
            saved.copy(linkedBarcode = "other"),
            saved.copy(linkedProductName = "Corrected"),
            saved.copy(linkedBrand = "Other brand"),
            saved.copy(linkedExpectedStock = 6),
            saved.copy(linkedUnitPrice = 2.0)
        )
        changes.forEach { edited ->
            val flow = kotlinx.coroutines.flow.MutableStateFlow(edited)
            assertFalse(acknowledgeSavedLiveTally(flow, saved, 7))
            assertEquals(edited, flow.value)
            assertFalse(flow.value.isSaved)
        }
        val torch = saved.copy(isTorchOn = true)
        val flow = kotlinx.coroutines.flow.MutableStateFlow(torch)
        assertTrue(acknowledgeSavedLiveTally(flow, saved, 7))
        assertEquals(torch.copy(isSaved = true, lastSavedSessionId = 7), flow.value)
    }

    @Test fun detectorFailurePreservesOnlyCertifiedUnsavedHistoricalTally() {
        val ready = LiveScanUiState(frameStatus = LiveFrameStatus.READY,
            validatedDetectorEpoch = 11, validatedTallyRevision = 5, cumulativeTrackCount = 3,
            depthMultiplier = 2, linkedBarcode = "synthetic")
        val retained = detachCertifiedTallyOrInvalidate(ready)
        assertTrue(retained.isDetachedReview)
        assertTrue(retained.isPaused)
        assertFalse(retained.canSaveLiveResult)
        assertFalse(retained.canSwitchBackend)
        assertTrue(retained.canSaveRetiredTally(null))
        assertTrue(retained.canSaveRetiredTally(12))
        assertEquals(6, retained.totalCountWithDepth)
        assertEquals(retained, detachCertifiedTallyOrInvalidate(retained))
        val flow = kotlinx.coroutines.flow.MutableStateFlow(retained)
        assertTrue(acknowledgeSavedLiveTally(flow, ready, 7))
        assertFalse(flow.value.canSaveRetiredTally(null))
        assertEquals(flow.value, detachCertifiedTallyOrInvalidate(flow.value))
        listOf(ready.copy(frameStatus = LiveFrameStatus.FAILED),
            ready.copy(validatedDetectorEpoch = null), ready.copy(isSaved = true)).forEach { invalid ->
            val failed = detachCertifiedTallyOrInvalidate(invalid)
            assertFalse(failed.isDetachedReview)
            assertFalse(failed.canSaveRetiredTally(null))
            assertFalse(failed.canSaveLiveResult)
        }
    }

    @Test fun detectorEpochReconcilesEvenWithoutObservingTransientReadinessLoss() {
        val fence = com.shelfpulse.ai.nativebridge.ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val original = requireNotNull(fence.detectorCurrent)
        val ready = LiveScanUiState(frameStatus = LiveFrameStatus.READY,
            validatedDetectorEpoch = original, validatedTallyRevision = 9,
            cumulativeTrackCount = 3, depthMultiplier = 2, linkedBarcode = "fixture")
        assertEquals(original, fence.detectorEpochChanges.value)
        assertEquals(ready, reconcileCertifiedDetector(ready, original))
        // Retiring just the tracker must not retire the detector certification.
        fence.claimFreshOwner({ true }, {})
        assertEquals(original, fence.detectorEpochChanges.value)
        assertEquals(ready, reconcileCertifiedDetector(ready, fence.detectorCurrent))
        assertFalse(fence.transition(true, { false }, {}))
        assertTrue(fence.transition(true, { true }, {}))
        val recovered = requireNotNull(fence.detectorEpochChanges.value)
        assertNotEquals(original, recovered)
        // No readiness-false callback was delivered to the old state.
        val reconciled = reconcileCertifiedDetector(ready, recovered)
        assertTrue(reconciled.isDetachedReview)
        assertTrue(reconciled.canSaveRetiredTally(null))
        assertEquals(6, reconciled.totalCountWithDepth)
        assertEquals(ready.linkedBarcode, reconciled.linkedBarcode)
        assertFalse(reconciled.canSaveLiveResult)
        assertEquals(reconciled, reconcileCertifiedDetector(reconciled, recovered))
        val newer = ready.copy(validatedDetectorEpoch = recovered, validatedTallyRevision = 10)
        assertEquals(newer, reconcileCertifiedDetector(newer, recovered))
    }

    @Test fun pendingLiveSaveBlocksInventoryMutationsAndDuplicateAdmission() {
        val saving = kotlinx.coroutines.flow.MutableStateFlow(false)
        val admission = LiveInventoryAdmission(saving)
        var depth = 1
        var sku = "original"
        assertTrue(admission.edit { depth = 2 })
        assertTrue(admission.begin())
        assertFalse(admission.begin())
        assertFalse(admission.edit { depth = 3 })
        assertFalse(admission.edit { sku = "different" })
        assertEquals(2, depth)
        assertEquals("original", sku)
        saving.value = false
        assertTrue(admission.edit { sku = "different" })
        assertEquals("different", sku)
    }

    @Test fun samePhotoOrVideoReviewCannotBeCommittedAgainAfterEarlierRevisionSaved() {
        val photo = SnapVerifyUiState(scanStatus = PhotoScanStatus.READY, generation = 4)
        assertTrue(photo.canCommitReview)
        val editedPhoto = photo.copy(depthMultiplier = 2, lastSavedSessionId = 7, committedEarlierSnapshot = true)
        assertTrue(editedPhoto.committedEarlierSnapshot)
        assertTrue(photo.copy(saveFailed = true).canCommitReview)
        assertTrue(editedPhoto.canSaveResult)
        assertFalse(editedPhoto.canCommitReview)
        assertFalse(editedPhoto.copy(depthMultiplier = 1).canCommitReview)
        assertTrue(photo.copy(generation = 5).canCommitReview)
        val video = VideoAuditUiState(auditStatus = VideoAuditStatus.COMPLETE, totalFrames = 2,
            currentFrame = 2, generation = 8)
        assertTrue(video.canCommitReview)
        val editedVideo = video.copy(depthMultiplier = 2, lastSavedSessionId = 8, committedEarlierSnapshot = true)
        assertTrue(editedVideo.committedEarlierSnapshot)
        assertTrue(video.copy(saveFailed = true).canCommitReview)
        assertTrue(editedVideo.canSave)
        assertFalse(editedVideo.canCommitReview)
        assertFalse(editedVideo.copy(depthMultiplier = 1).canCommitReview)
        assertTrue(video.copy(generation = 9).canCommitReview)
    }

    @Test fun replacedDetectorDropsUncertifiedIdsAndPreservesCertifiedTally() {
        for (status in listOf(LiveFrameStatus.WAITING, LiveFrameStatus.FAILED)) {
            val old = LiveScanUiState(frameStatus = status, cumulativeTrackCount = 12,
                frameWidth = 640, frameHeight = 480, linkedBarcode = "fixture", depthMultiplier = 2)
            val recovered = reconcileDetectorReplacement(old, 22)
            assertEquals(LiveFrameStatus.WAITING, recovered.frameStatus)
            assertEquals(0, recovered.cumulativeTrackCount)
            assertEquals(0, recovered.frameWidth)
            assertFalse(recovered.canSaveLiveResult)
            assertFalse(recovered.isDetachedReview)
            assertEquals(old.linkedBarcode, recovered.linkedBarcode)
            assertEquals(2, recovered.depthMultiplier)
        }
        val ready = LiveScanUiState(frameStatus = LiveFrameStatus.READY,
            validatedDetectorEpoch = 21, validatedTallyRevision = 5, cumulativeTrackCount = 3)
        val retained = reconcileDetectorReplacement(ready, 22)
        assertTrue(retained.isDetachedReview)
        assertEquals(3, retained.cumulativeTrackCount)
        assertTrue(retained.canSaveRetiredTally(null))
        val fresh = ready.copy(validatedDetectorEpoch = 22)
        assertEquals(fresh, reconcileDetectorReplacement(fresh, 22))
    }

}
