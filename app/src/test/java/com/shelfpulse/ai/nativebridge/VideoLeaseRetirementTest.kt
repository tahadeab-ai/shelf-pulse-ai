package com.shelfpulse.ai.nativebridge

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class VideoLeaseRetirementTest {
    private fun readyFence() = ModelEpochFence().also {
        assertTrue(it.transition(true, { true }, {}))
    }

    @Test fun cancelDoesNotWaitForBlockedMediaAndOldFrameCannotEnterNewTracker() {
        val fence = readyFence()
        val detector = fence.detectorCurrent
        val admission = VideoLeaseAdmission()
        val epoch = fence.claimVideoTracker(detector, { true }, {}, admission::tryClaim)!!
        assertTrue(admission.publish(epoch))
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val media = worker.submit<Boolean> {
                entered.countDown()
                check(unblock.await(5, SECONDS))
                fence.runIfCurrent(epoch) { true } == null
            }
            assertTrue(entered.await(5, SECONDS))
            val retired = admission.cancel()!!
            fence.retireVideoTracker(retired)
            assertFalse(media.isDone)
            assertNull(fence.activeVideoEpoch.value)
            assertEquals(detector, fence.detectorCurrent)
            assertEquals(true, fence.runIfDetectorCurrent(detector) { true })
            val live = fence.claimLiveTracker(detector, { true }, {}, { true })
            assertNotNull(live)
            val newer = fence.claimVideoTracker(detector, { true }, {}, { true })!!
            fence.retireVideoTracker(epoch)
            fence.releaseVideoTracker(epoch)
            assertEquals(newer, fence.activeVideoEpoch.value)
            unblock.countDown()
            assertTrue(media.get(5, SECONDS))
        } finally {
            unblock.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun cancellationBetweenNativeClaimAndPublicationRetiresLateLease() {
        val fence = readyFence()
        val detector = fence.detectorCurrent
        val admission = VideoLeaseAdmission()
        val epoch = fence.claimVideoTracker(detector, { true }, {}, admission::tryClaim)!!
        assertNull(admission.cancel())
        assertFalse(admission.publish(epoch))
        fence.retireVideoTracker(epoch)
        assertNull(fence.activeVideoEpoch.value)
        assertNull(fence.runIfCurrent(epoch) { true })
        assertEquals(detector, fence.detectorCurrent)
        assertNotNull(fence.claimLiveTracker(detector, { true }, {}, { true }))
    }

    @Test fun retirementSerializesWithActualNativeMonitor() {
        val fence = readyFence()
        val epoch = fence.claimVideoTracker(fence.detectorCurrent, { true }, {}, { true })!!
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val retireStarted = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val inFlight = workers.submit<Boolean> {
                fence.runIfCurrent(epoch) {
                    entered.countDown()
                    check(leave.await(5, SECONDS))
                    true
                } == true
            }
            assertTrue(entered.await(5, SECONDS))
            val retire = workers.submit {
                retireStarted.countDown()
                fence.retireVideoTracker(epoch)
            }
            assertTrue(retireStarted.await(5, SECONDS))
            assertEquals(epoch, fence.activeVideoEpoch.value)
            assertFalse(retire.isDone)
            leave.countDown()
            assertTrue(inFlight.get(5, SECONDS))
            retire.get(5, SECONDS)
            assertNull(fence.activeVideoEpoch.value)
            assertNull(fence.runIfCurrent(epoch) { true })
        } finally {
            leave.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun queuedNativeCallChecksCancellationBeforeDelayedRetirement() {
        val fence = readyFence()
        val admission = VideoLeaseAdmission()
        val epoch = fence.claimVideoTracker(fence.detectorCurrent, { true }, {}, admission::tryClaim)!!
        assertTrue(admission.publish(epoch))
        val nativeEntered = CountDownLatch(1)
        val unlockNative = CountDownLatch(1)
        val queued = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val inFlight = workers.submit<Boolean> {
                fence.runIfCurrent(epoch) {
                    nativeEntered.countDown()
                    check(unlockNative.await(5, SECONDS))
                    true
                } == true
            }
            assertTrue(nativeEntered.await(5, SECONDS))
            val waiting = workers.submit<Boolean> {
                queued.countDown()
                fence.runIfCurrent(epoch) { admission.active(epoch) } == true
            }
            assertTrue(queued.await(5, SECONDS))
            // Cancellation wins, while the asynchronous retirement is deliberately held.
            assertEquals(epoch, admission.cancel())
            assertEquals(epoch, fence.activeVideoEpoch.value)
            unlockNative.countDown()
            assertTrue(inFlight.get(5, SECONDS))
            assertFalse(waiting.get(5, SECONDS))
            assertEquals(epoch, fence.activeVideoEpoch.value)
            fence.retireVideoTracker(epoch)
            assertNull(fence.activeVideoEpoch.value)
        } finally {
            unlockNative.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun cancelledPendingAdmissionNeverClaims() {
        val admission = VideoLeaseAdmission()
        assertNull(admission.cancel())
        assertFalse(admission.tryClaim())
    }
}
