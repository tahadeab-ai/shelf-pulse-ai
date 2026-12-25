package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.nativebridge.ModelEpochFence
import com.shelfpulse.ai.nativebridge.TrackerAdmission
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

    @Test fun nativeContentionRemainsStickyAfterScreenWithdrawsBeforeOwnerPublication() {
        val fence = ModelEpochFence()
        val gate = InitialLiveRetryGate()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        // The screen initially sees no lease and queues Live, then Video wins.
        assertEquals(InitialLiveAdmission.CLAIM,
            initialLiveAdmission(false, gate.waiting.value, false, fence.activeVideoEpoch.value))
        val first = TrackerAdmission()
        val video = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        var reset = false
        val replacement = fence.claimLiveTracker(detector, { reset = true; true }, {},
            { gate.admitNative(false, first::tryClaim) }, gate::observeVideoBusy)
        assertNull(replacement)
        assertFalse(reset)
        // ON_STOP withdraws the permit before its worker can publish anything.
        first.cancel()
        fence.releaseVideoTracker(video)
        assertTrue(gate.waiting.value)
        assertEquals(InitialLiveAdmission.SKIP,
            initialLiveAdmission(false, gate.waiting.value, false, fence.activeVideoEpoch.value))
        assertEquals(video, fence.current)
        assertEquals(detector, fence.detectorCurrent)
        // Only an explicit retry after the release can claim and clear waiting.
        val retry = TrackerAdmission()
        val live = requireNotNull(fence.claimLiveTracker(detector, { true }, {},
            { gate.admitNative(true, retry::tryClaim) }, gate::observeVideoBusy))
        gate.publishClaimedOwner()
        assertFalse(gate.waiting.value)
        assertNotEquals(video, fence.epochForOwner(live))
    }

    @Test fun queuedAutomaticClaimCannotBypassNativeContentionLatch() {
        val fence = ModelEpochFence()
        val gate = InitialLiveRetryGate()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val first = TrackerAdmission()
        val queued = TrackerAdmission()
        assertEquals(InitialLiveAdmission.CLAIM, initialLiveAdmission(false, gate.waiting.value, false, null))
        val video = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        assertNull(fence.claimLiveTracker(detector, { fail("Video lease reset"); false }, {},
            { gate.admitNative(false, first::tryClaim) }, gate::observeVideoBusy))
        first.cancel()
        fence.releaseVideoTracker(video)
        assertNull(fence.claimLiveTracker(detector, { fail("Queued automatic reset"); false }, {},
            { gate.admitNative(false, queued::tryClaim) }, gate::observeVideoBusy))
        assertEquals(video, fence.current)
        assertTrue(gate.waiting.value)
    }
    @Test fun cancelledPermitBeforeNativeAdmissionNeitherClaimsNorCreatesContention() {
        val fence = ModelEpochFence()
        val gate = InitialLiveRetryGate()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val cancelled = TrackerAdmission()
        cancelled.cancel()
        val video = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        assertNull(fence.claimLiveTracker(detector, { fail("Cancelled reset"); false }, {},
            { gate.admitNative(false, cancelled::tryClaim) }, gate::observeVideoBusy))
        assertFalse(gate.waiting.value)
        fence.releaseVideoTracker(video)
        val latest = TrackerAdmission()
        val live = requireNotNull(fence.claimLiveTracker(detector, { true }, {},
            { gate.admitNative(false, latest::tryClaim) }, gate::observeVideoBusy))
        assertFalse(gate.waiting.value)
        assertNotEquals(video, fence.epochForOwner(live))
    }
}
