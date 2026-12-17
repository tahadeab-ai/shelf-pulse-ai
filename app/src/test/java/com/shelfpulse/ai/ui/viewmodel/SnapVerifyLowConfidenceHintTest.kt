package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.domain.model.DetectionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapVerifyLowConfidenceHintTest {
    private val ready = SnapVerifyUiState(scanStatus = PhotoScanStatus.READY)
    private fun box(score: Float) = DetectionResult(
        x1 = 0.1f, y1 = 0.1f, x2 = 0.2f, y2 = 0.2f, score = score
    )

    @Test fun hintsForNativeCandidatesWithoutChangingZeroCount() {
        for (score in listOf(0.25f, 0.303f, 0.319f)) {
            val state = ready.copy(detections = listOf(box(score)))
            assertTrue(state.showLowConfidenceReviewHint)
            assertTrue(state.visibleDetections.isEmpty())
            assertEquals(0, state.frontFacings)
            assertEquals(0, state.totalCountWithDepth)
            assertTrue(state.canSaveResult)
        }
    }

    @Test fun doesNotHintForAnEmptyOutOfRangeOrAlreadyCountedResult() {
        assertFalse(ready.showLowConfidenceReviewHint)
        for (score in listOf(Float.NaN, 0.249f, 0.32f, 0.40f)) {
            assertFalse(ready.copy(detections = listOf(box(score))).showLowConfidenceReviewHint)
        }
        assertFalse(ready.copy(detections = listOf(box(0.303f), box(0.50f))).showLowConfidenceReviewHint)
    }

    @Test fun hidesHintOnFailedPendingTiledSavedOrManuallyChangedResults() {
        val state = ready.copy(detections = listOf(box(0.303f)))
        for (status in listOf(PhotoScanStatus.FAILED, PhotoScanStatus.RUNNING, PhotoScanStatus.IDLE)) {
            assertFalse(state.copy(scanStatus = status).showLowConfidenceReviewHint)
        }
        assertFalse(state.copy(scanMode = ScanMode.SAHI_2X2).showLowConfidenceReviewHint)
        assertFalse(state.copy(isSaved = true).showLowConfidenceReviewHint)
        assertFalse(state.copy(liveConfFilter = 0.25f).showLowConfidenceReviewHint)
        assertFalse(state.copy(detections = state.detections + box(0.60f).copy(isExcluded = true)).showLowConfidenceReviewHint)
        assertFalse(state.copy(detections = state.detections + box(1f).copy(isManualMarker = true)).showLowConfidenceReviewHint)
    }
}
