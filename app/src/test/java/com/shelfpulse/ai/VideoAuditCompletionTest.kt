package com.shelfpulse.ai

import com.shelfpulse.ai.ui.viewmodel.VideoAuditStatus
import com.shelfpulse.ai.ui.viewmodel.VideoAuditUiState
import com.shelfpulse.ai.ui.viewmodel.scheduledVideoSamples
import com.shelfpulse.ai.ui.viewmodel.videoAuditFailureStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAuditCompletionTest {
    @Test fun sampleScheduleNeverRequestsTheExactEndOrInventsAnInvalidDuration() {
        assertEquals(0, scheduledVideoSamples(0))
        assertEquals(0, scheduledVideoSamples(-1))
        assertEquals(1, scheduledVideoSamples(1))
        assertEquals(1, scheduledVideoSamples(250))
        assertEquals(2, scheduledVideoSamples(251))
        assertEquals(4, scheduledVideoSamples(1000))
        assertEquals(0, scheduledVideoSamples(Long.MAX_VALUE))
    }

    @Test fun missingSamplesDistinguishPartialFromFailed() {
        assertEquals(VideoAuditStatus.FAILED, videoAuditFailureStatus(0))
        assertEquals(VideoAuditStatus.PARTIAL, videoAuditFailureStatus(1))
    }

    @Test fun onlyAllProcessedSamplesCanBeSavedIncludingARealEmptyResult() {
        val base = VideoAuditUiState(totalFrames = 4, currentFrame = 4,
            auditStatus = VideoAuditStatus.COMPLETE, linkedExpectedStock = 5)
        assertTrue(base.canSave)
        assertEquals(0, base.frontFacings)
        assertFalse(base.copy(currentFrame = 3).canSave)
        assertFalse(base.copy(totalFrames = 0, currentFrame = 0).canSave)
        for (status in VideoAuditStatus.values().filter { it != VideoAuditStatus.COMPLETE }) {
            val failed = base.copy(auditStatus = status)
            assertFalse(failed.canSave)
            assertNull(failed.variance)
        }
    }
}
