package com.shelfpulse.ai.ui.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class DraftCompletionTest {
    @Test
    fun delayedPhotoSaveCannotClearNewCaptureOrEditedSnapshot() {
        val saved = SnapVerifyUiState(generation = 1, scanStatus = PhotoScanStatus.READY)
        val newer = saved.copy(generation = 2)
        val cleared = SnapVerifyUiState(generation = 2)
        val flow = MutableStateFlow(newer)
        assertFalse(completeSavedDraft(flow, saved, cleared))
        assertEquals(newer, flow.value)
        val edited = saved.copy(depthMultiplier = 3)
        flow.value = edited
        assertFalse(completeSavedDraft(flow, saved, cleared))
        assertEquals(edited, flow.value)
        flow.value = saved
        assertTrue(completeSavedDraft(flow, saved, cleared))
        assertEquals(cleared, flow.value)
    }

    @Test
    fun delayedVideoSaveCannotClearNewRunningAudit() {
        val saved = VideoAuditUiState(generation = 1, auditStatus = VideoAuditStatus.COMPLETE,
            totalFrames = 2, currentFrame = 2)
        val running = VideoAuditUiState(generation = 2, auditStatus = VideoAuditStatus.RUNNING,
            totalFrames = 5, currentFrame = 1)
        val flow = MutableStateFlow(running)
        val cleared = VideoAuditUiState(generation = 2)
        assertFalse(completeSavedDraft(flow, saved, cleared))
        assertEquals(running, flow.value)
        flow.value = saved
        assertTrue(completeSavedDraft(flow, saved, cleared))
        assertEquals(cleared, flow.value)
    }
}
