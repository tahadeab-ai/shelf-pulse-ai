package com.shelfpulse.ai

import com.google.common.truth.Truth.assertThat
import com.shelfpulse.ai.domain.model.DetectionResult
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyUiState
import com.shelfpulse.ai.ui.viewmodel.manualCaptureAccepted
import org.junit.Test

class ManualPhotoReviewTest {
    @Test fun manualCaptureRejectsMissingStaleAndDuplicateCameraTickets() {
        assertThat(manualCaptureAccepted(null, 5, false, true)).isFalse()
        assertThat(manualCaptureAccepted(4, 5, false, true)).isFalse()
        assertThat(manualCaptureAccepted(5, 5, true, true)).isFalse()
        assertThat(manualCaptureAccepted(5, 5, false, true)).isTrue()
        assertThat(manualCaptureAccepted(5, 5, true, false)).isTrue()
    }

    @Test fun manualStateIsNotInferenceAndMissingPhotoCannotBeSaved() {
        val manual = SnapVerifyUiState(scanStatus = PhotoScanStatus.MANUAL_REVIEW)
        assertThat(manual.isManualReview).isTrue()
        assertThat(manual.scanStatus).isNotEqualTo(PhotoScanStatus.READY)
        assertThat(manual.canCommitReview).isFalse()
        assertThat(manual.showLowConfidenceReviewHint).isFalse()
        assertThat(manual.isProcessing).isFalse()
        assertThat(MANUAL_SNAP_MODE).isEqualTo("SNAP_MANUAL_REVIEW")
    }

    @Test fun manualMarkerHasNoConfidenceRequirement() {
        val manual = SnapVerifyUiState(
            scanStatus = PhotoScanStatus.MANUAL_REVIEW,
            detections = listOf(DetectionResult(x1 = 0f, y1 = 0f, x2 = 0.1f, y2 = 0.1f,
                score = 0f, isManualMarker = true)),
            depthMultiplier = 2
        )
        assertThat(manual.visibleCount).isEqualTo(1)
        assertThat(manual.totalCountWithDepth).isEqualTo(2)
    }

    @Test fun nativeFailureStillCannotBeSavedAndNativeReadyIsUnchanged() {
        assertThat(SnapVerifyUiState(scanStatus = PhotoScanStatus.FAILED).canSaveResult).isFalse()
        assertThat(SnapVerifyUiState(scanStatus = PhotoScanStatus.READY).canSaveResult).isTrue()
    }
}
