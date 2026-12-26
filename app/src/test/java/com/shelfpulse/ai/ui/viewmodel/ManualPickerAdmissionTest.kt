package com.shelfpulse.ai.ui.viewmodel

import org.junit.Assert.*
import org.junit.Test

class ManualPickerAdmissionTest {
    @Test fun manualPickerRebasesTicketAndGenerationAfterExactSuccessfulClear() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(4, 4))
        picker.afterSavedDraftCleared(4, 5, manualOnly = true)
        assertEquals(5L, picker.consume(5, 5))
        assertNull(picker.consume(5, 5))
    }

    @Test fun replacementOrResetNeverBorrowsManualPickerTicket() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(4, 4))
        picker.afterSavedDraftCleared(5, 6, manualOnly = true)
        assertNull(picker.consume(6, 6))
        assertTrue(picker.begin(6, 6))
        picker.afterSavedDraftCleared(6, 8, manualOnly = true)
        assertNull(picker.consume(8, 8))
    }

    @Test fun weightedPickerKeepsNativeEpochAndRejectsReload() {
        val picker = PickerAdmission()
        assertTrue(picker.begin(90, 4))
        picker.afterSavedDraftCleared(4, 5)
        assertEquals(90L, picker.consume(90, 5))
        assertTrue(picker.begin(90, 5))
        picker.afterSavedDraftCleared(5, 6)
        assertNull(picker.consume(91, 6))
    }
}
