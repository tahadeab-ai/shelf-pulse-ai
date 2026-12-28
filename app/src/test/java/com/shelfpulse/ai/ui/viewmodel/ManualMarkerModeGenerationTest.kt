package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.domain.model.ManualMarkerMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ManualMarkerModeGenerationTest {
    @Test fun sameGenerationRetainsSelectionAcrossOrdinaryUiUpdates() {
        val review = SnapVerifyUiState(
            generation = 4, scanStatus = PhotoScanStatus.MANUAL_REVIEW,
            manualMarkerModeGeneration = 4, manualMarkerModeSelection = ManualMarkerMode.REVIEW
        )
        assertEquals(ManualMarkerMode.REVIEW, review.manualMarkerMode)
        assertEquals(ManualMarkerMode.REVIEW, review.copy(showLabels = true).manualMarkerMode)
        assertEquals(ManualMarkerMode.REVIEW, review.copy(depthMultiplier = 2).manualMarkerMode)
    }

    @Test fun replacementOrClearedDraftDefaultsToAdd() {
        val review = SnapVerifyUiState(
            generation = 4, scanStatus = PhotoScanStatus.MANUAL_REVIEW,
            manualMarkerModeGeneration = 4, manualMarkerModeSelection = ManualMarkerMode.REVIEW
        )
        assertEquals(ManualMarkerMode.ADD, review.copy(generation = 5).manualMarkerMode)
        assertEquals(ManualMarkerMode.ADD, SnapVerifyUiState(generation = 5).manualMarkerMode)
        assertEquals(ManualMarkerMode.ADD, SnapVerifyUiState().manualMarkerMode)
    }
}
