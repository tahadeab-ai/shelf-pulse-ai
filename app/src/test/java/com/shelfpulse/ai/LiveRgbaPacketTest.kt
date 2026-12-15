package com.shelfpulse.ai

import com.shelfpulse.ai.nativebridge.isCompleteLiveRgbaPacket
import com.shelfpulse.ai.ui.viewmodel.LiveFrameStatus
import com.shelfpulse.ai.ui.viewmodel.LiveScanUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRgbaPacketTest {
    @Test fun successfulEmptyIsDistinctFromMissingOrMalformedOutput() {
        assertTrue(isCompleteLiveRgbaPacket(FloatArray(10)))
        assertFalse(isCompleteLiveRgbaPacket(FloatArray(0)))
        assertFalse(isCompleteLiveRgbaPacket(FloatArray(10).apply { this[0] = 1f }))
        assertFalse(isCompleteLiveRgbaPacket(FloatArray(17).apply { this[0] = Float.NaN }))
    }

    @Test fun aCompleteDetectionMustMatchTheHeader() {
        assertTrue(isCompleteLiveRgbaPacket(FloatArray(17).apply { this[0] = 1f }))
        assertFalse(isCompleteLiveRgbaPacket(FloatArray(16).apply { this[0] = 1f }))
        assertFalse(isCompleteLiveRgbaPacket(FloatArray(17).apply {
            this[0] = 1f
            this[10] = Float.POSITIVE_INFINITY
        }))
    }

    @Test fun onlyReadyStateCanBeSavedEvenIfAnOlderFrameHadDetections() {
        assertFalse(LiveScanUiState().canSaveLiveResult)
        assertTrue(LiveScanUiState(frameStatus = LiveFrameStatus.READY).canSaveLiveResult)
        assertFalse(LiveScanUiState(frameStatus = LiveFrameStatus.FAILED, cumulativeTrackCount = 9).canSaveLiveResult)
    }
}
