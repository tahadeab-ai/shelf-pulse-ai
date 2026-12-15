package com.shelfpulse.ai

import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoScanStatusTest {
    @Test fun completedEmptyScanCanBeSaved() {
        val state = SnapVerifyUiState(scanStatus = PhotoScanStatus.READY)
        assertTrue(state.canSaveResult)
        assertEquals(0, state.frontFacings)
    }

    @Test fun failedOrUnfinishedScanCannotBeSavedOrShowInventoryDifferences() {
        for (status in listOf(PhotoScanStatus.IDLE, PhotoScanStatus.RUNNING, PhotoScanStatus.FAILED)) {
            val state = SnapVerifyUiState(scanStatus = status, linkedExpectedStock = 10, linkedUnitPrice = 2.0)
            assertFalse(state.canSaveResult)
            assertNull(state.variance)
            assertNull(state.totalFinancialValue)
        }
    }
}
