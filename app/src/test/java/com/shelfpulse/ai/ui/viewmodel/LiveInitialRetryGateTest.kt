package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.nativebridge.ModelEpochFence
import org.junit.Assert.*
import org.junit.Test

class LiveInitialRetryGateTest {
    @Test fun observedVideoReleaseBeforeQueuedWorkerCannotStartLiveAutomatically() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val video = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        // The selected Live screen observes the lease before any background
        // worker could run. The decision must synchronously latch waiting.
        val first = initialLiveAdmission(false, false, false, fence.activeVideoEpoch.value)
        assertEquals(InitialLiveAdmission.WAIT_FOR_VIDEO, first)
        val waiting = first == InitialLiveAdmission.WAIT_FOR_VIDEO
        fence.releaseVideoTracker(video)
        // Lifecycle/navigation reconciliation now runs after the release.
        assertEquals(InitialLiveAdmission.SKIP,
            initialLiveAdmission(false, waiting, false, fence.activeVideoEpoch.value))
        assertEquals(video, fence.current)
        assertEquals(detector, fence.detectorCurrent)
        assertEquals(InitialLiveAdmission.CLAIM,
            initialLiveAdmission(false, waiting, true, fence.activeVideoEpoch.value))
        val live = requireNotNull(fence.claimLiveTracker(detector, { true }, {}, { true }))
        assertNotEquals(video, fence.epochForOwner(live))
        assertEquals(detector, fence.detectorCurrent)
    }

    @Test fun explicitRetryRequiresPreviouslyBlockedOwnerAndNoActiveVideo() {
        assertEquals(InitialLiveAdmission.SKIP, initialLiveAdmission(false, false, true, null))
        assertEquals(InitialLiveAdmission.WAIT_FOR_VIDEO, initialLiveAdmission(false, true, true, 8))
        assertEquals(InitialLiveAdmission.SKIP, initialLiveAdmission(true, true, true, null))
        assertEquals(InitialLiveAdmission.CLAIM, initialLiveAdmission(false, false, false, null))
    }
}
