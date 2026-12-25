package com.shelfpulse.ai.nativebridge

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ModelEpochFenceTest {
    @Test
    fun failedReloadRetiresQueuedInferenceAndLateSaveReset() {
        val fence = ModelEpochFence()
        assertNull(fence.current)
        var ready = false
        assertTrue(fence.transition(true, { true }, { ready = it }))
        val old = fence.current!!
        assertTrue(ready)
        assertTrue(fence.transition(false, { true }, { ready = it }))
        assertEquals(old, fence.current) // successful backend switch retains native tracker
        assertFalse(fence.transition(false, { false }, { ready = it }))
        assertFalse(ready)
        assertNull(fence.current)
        var trackerMutations = 0
        assertNull(fence.runIfCurrent(old) { ++trackerMutations })
        assertTrue(fence.transition(true, { true }, { ready = it }))
        val fresh = fence.current!!
        assertNotEquals(old, fresh)
        assertTrue(ready)
        assertNull(fence.runIfCurrent(old) { ++trackerMutations }) // late save callback
        assertNull(fence.runIfCurrent(old) { ++trackerMutations }) // old frame/video job
        assertEquals(0, trackerMutations)
        assertEquals(1, fence.runIfCurrent(fresh) { ++trackerMutations })
    }

    @Test
    fun replacementWaitsForInFlightMutationAndRejectsTheOldNextCall() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val old = fence.current!!
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val transitionAttempted = CountDownLatch(1)
        val transitioned = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val frame = pool.submit<Int?> {
                fence.runIfCurrent(old) {
                    entered.countDown()
                    check(unblock.await(3, TimeUnit.SECONDS))
                    7
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val reload = pool.submit<Boolean> {
                transitionAttempted.countDown()
                fence.transition(true, { transitioned.countDown(); true }, {})
            }
            assertTrue(transitionAttempted.await(3, TimeUnit.SECONDS))
            assertFalse(transitioned.await(100, TimeUnit.MILLISECONDS))
            unblock.countDown()
            assertEquals(7, frame.get(3, TimeUnit.SECONDS))
            assertTrue(reload.get(3, TimeUnit.SECONDS))
            assertNull(fence.runIfCurrent(old) { error("stale inference executed") })
        } finally {
            unblock.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun transitionExceptionInvalidatesCurrentEpoch() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val old = fence.current!!
        var ready = true
        try {
            fence.transition(false, { error("backend failed") }, { ready = it })
            fail("Expected backend exception")
        } catch (_: IllegalStateException) {
            assertFalse(ready)
            assertNull(fence.current)
            assertNull(fence.runIfCurrent(old) { error("stale call executed") })
        }
    }
    @Test
    fun newLiveOwnerStartsFreshTrackerAndRetiresOldOwnerEvenAfterRecovery() {
        val fence = ModelEpochFence()
        var resets = 0
        val firstOwner = fence.claimFreshOwner({ resets++; true }, {})
        assertEquals(0, resets) // not initialized; native initialization creates tracker
        fence.transition(true, { true }, {})
        val old = fence.epochForOwner(firstOwner)!!
        val secondOwner = fence.claimFreshOwner({ resets++; true }, {})
        assertEquals(1, resets)
        assertEquals(secondOwner, fence.liveOwner.value)
        assertNull(fence.epochForOwner(firstOwner))
        assertNotEquals(old, fence.epochForOwner(secondOwner))
        assertNull(fence.runIfCurrent(old) { error("retired tracker mutation") })
        fence.transition(false, { false }, {})
        fence.transition(true, { true }, {})
        assertNull(fence.epochForOwner(firstOwner))
        assertNotNull(fence.epochForOwner(secondOwner))
    }

    @Test
    fun failedOwnerResetRequiresNativeRecovery() {
        val fence = ModelEpochFence()
        var ready = true
        fence.transition(true, { true }, {})
        val owner = fence.claimFreshOwner({ false }, { ready = it })
        assertFalse(ready)
        assertNull(fence.epochForOwner(owner))
    }
    @Test
    fun uiAdmissionDoesNotWaitForNativeInferenceButRejectsRetiredEpoch() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val old = fence.current!!
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val frame = pool.submit<Int?> {
                fence.runIfCurrent(old) {
                    entered.countDown()
                    check(unblock.await(5, TimeUnit.SECONDS))
                    7
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val admitted = pool.submit<Boolean?> { fence.admitIfCurrent(old) { true } }
            assertEquals(true, admitted.get(1, TimeUnit.SECONDS))
            unblock.countDown()
            assertEquals(7, frame.get(3, TimeUnit.SECONDS))
            fence.transition(true, { true }, {})
            assertNull(fence.admitIfCurrent(old) { error("stale draft admitted") })
        } finally {
            unblock.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun admissionRejectsDuringModelReplacementWithoutWaitingForLoad() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val old = fence.current!!
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val load = pool.submit<Boolean> {
                fence.transition(true, {
                    entered.countDown()
                    check(unblock.await(5, TimeUnit.SECONDS))
                    true
                }, {})
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val admitted = pool.submit<Boolean?> { fence.admitIfCurrent(old) { true } }
            assertNull(admitted.get(1, TimeUnit.SECONDS))
            unblock.countDown()
            assertTrue(load.get(3, TimeUnit.SECONDS))
            assertNotEquals(old, fence.current)
        } finally {
            unblock.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun trackerOnlyClaimPreservesUntrackedDetectorButReloadAndFailureRetireIt() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val detector = fence.detectorCurrent!!
        val tracked = fence.current!!
        assertNotEquals(detector, tracked)
        fence.claimFreshOwner({ true }, {})
        assertEquals(detector, fence.detectorCurrent)
        assertNotEquals(tracked, fence.current)
        assertNull(fence.runIfCurrent(tracked) { error("retired tracker mutated") })
        assertNull(fence.runIfCurrent(detector) { error("detector token accepted for tracker") })
        assertEquals(7, fence.runIfDetectorCurrent(detector) { 7 })
        assertEquals(true, fence.admitIfDetectorCurrent(detector) { true })
        fence.transition(false, { true }, {})
        assertEquals(detector, fence.detectorCurrent)
        fence.transition(true, { true }, {})
        assertNotEquals(detector, fence.detectorCurrent)
        assertNull(fence.runIfDetectorCurrent(detector) { error("retired detector used") })
        val replacement = fence.detectorCurrent!!
        fence.claimFreshOwner({ false }, {})
        assertNull(fence.detectorCurrent)
        assertNull(fence.current)
        assertNull(fence.admitIfDetectorCurrent(replacement) { error("failed reset admitted work") })
    }

    @Test
    fun mediaAdmissionRemainsAvailableDuringTrackerOnlyResetButNotModelLoad() {
        val fence = ModelEpochFence()
        fence.transition(true, { true }, {})
        val detector = fence.detectorCurrent!!
        val tracked = fence.current!!
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val claim = pool.submit<Long> {
                fence.claimFreshOwner({
                    entered.countDown()
                    check(unblock.await(5, TimeUnit.SECONDS))
                    true
                }, {})
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val detectorAdmission = pool.submit<Boolean?> { fence.admitIfDetectorCurrent(detector) { true } }
            assertEquals(true, detectorAdmission.get(1, TimeUnit.SECONDS))
            assertNull(fence.admitIfCurrent(tracked) { error("retired tracker admitted") })
            unblock.countDown()
            claim.get(3, TimeUnit.SECONDS)
            assertEquals(detector, fence.detectorCurrent)
            fence.transition(true, {
                assertNull(fence.admitIfDetectorCurrent(detector) { error("model load admitted media") })
                true
            }, {})
        } finally {
            unblock.countDown()
            pool.shutdownNow()
        }
    }
    @Test fun videoClaimRetiresLiveSaveResetAndEarlierVideoWithoutRetiringDetector() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        var resets = 0
        val owner = fence.claimFreshOwner({ ++resets; true }, {})
        val liveEpoch = requireNotNull(fence.epochForOwner(owner))
        val detector = requireNotNull(fence.detectorCurrent)
        val videoEpoch = requireNotNull(fence.claimVideoTracker(detector, { ++resets; true }, {}, { true }))
        assertNotEquals(liveEpoch, videoEpoch)
        assertEquals(2, resets)
        assertEquals(detector, fence.detectorEpochChanges.value)
        assertEquals(videoEpoch, fence.trackedEpochChanges.value)
        assertNull(fence.epochForOwner(owner))
        assertNull(fence.runIfCurrent(liveEpoch) { ++resets }) // delayed Live save reset
        assertEquals(2, resets)
        assertEquals(7, fence.runIfCurrent(videoEpoch) { 7 })
        val nextVideo = requireNotNull(fence.claimVideoTracker(detector, { ++resets; true }, {}, { true }))
        assertNotEquals(videoEpoch, nextVideo)
        assertNull(fence.runIfCurrent(videoEpoch) { error("old audit frame executed") })
        assertEquals(nextVideo, fence.trackedEpochChanges.value)
    }

    @Test fun staleVideoAdmissionCannotRetireReplacementTracker() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val original = requireNotNull(fence.detectorCurrent)
        assertFalse(fence.transition(true, { false }, {}))
        assertNull(fence.trackedEpochChanges.value)
        assertTrue(fence.transition(true, { true }, {}))
        val replacement = requireNotNull(fence.detectorCurrent)
        val epoch = fence.current
        val owner = fence.liveOwner.value
        assertNotEquals(original, replacement)
        assertNull(fence.claimVideoTracker(original, { error("stale video reset executed") }, {}, { true }))
        assertEquals(epoch, fence.current)
        assertEquals(owner, fence.liveOwner.value)
        assertEquals(replacement, fence.detectorCurrent)
    }

    @Test fun cancelledQueuedVideoClaimDoesNotRetireCurrentLiveOwner() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val owner = fence.claimFreshOwner({ true }, {})
        val tracked = requireNotNull(fence.epochForOwner(owner))
        val detector = requireNotNull(fence.detectorCurrent)
        val admission = VideoTrackerAdmission()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submitted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val native = pool.submit<Boolean?> {
                fence.runIfCurrent(tracked) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    true
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // Short UI admission must remain usable during native inference.
            assertEquals(true, fence.admitIfCurrent(tracked) { true })
            val queued = pool.submit<Long?> {
                submitted.countDown()
                fence.claimVideoTracker(detector, { error("cancelled audit reset tracker") }, {}, admission::tryClaim)
            }
            assertTrue(submitted.await(3, TimeUnit.SECONDS))
            admission.cancel()
            release.countDown()
            assertEquals(true, native.get(3, TimeUnit.SECONDS))
            assertNull(queued.get(3, TimeUnit.SECONDS))
            assertEquals(owner, fence.liveOwner.value)
            assertEquals(tracked, fence.epochForOwner(owner))
            assertEquals(tracked, fence.trackedEpochChanges.value)
            val valid = VideoTrackerAdmission()
            val next = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, valid::tryClaim))
            assertNotEquals(tracked, next)
            assertFalse(valid.tryClaim())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }


    @Test fun withdrawnLiveClaimCannotRetireAnotherOwnerWhileWaitingForNativeMonitor() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val owner = fence.claimFreshOwner({ true }, {})
        val detector = requireNotNull(fence.detectorCurrent)
        val tracked = requireNotNull(fence.current)
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val requesting = CountDownLatch(1)
        val permit = TrackerAdmission()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val frame = pool.submit<Int?> {
                fence.runIfCurrent(tracked) {
                    entered.countDown()
                    check(unblock.await(5, TimeUnit.SECONDS))
                    7
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val claim = pool.submit<Long?> {
                requesting.countDown()
                fence.claimLiveTracker(detector, { error("withdrawn Live reset tracker") }, {}, permit::tryClaim)
            }
            assertTrue(requesting.await(3, TimeUnit.SECONDS))
            permit.cancel()
            unblock.countDown()
            assertEquals(7, frame.get(3, TimeUnit.SECONDS))
            assertNull(claim.get(3, TimeUnit.SECONDS))
            assertEquals(owner, fence.liveOwner.value)
            assertEquals(tracked, fence.epochForOwner(owner))
            val live = TrackerAdmission()
            val next = requireNotNull(fence.claimLiveTracker(detector, { true }, {}, live::tryClaim))
            assertNotEquals(owner,next)
            assertNull(fence.epochForOwner(owner))
            assertEquals(detector, fence.detectorCurrent)
        } finally {
            unblock.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun liveIsRejectedWhileVideoLeaseIsActiveAndExplicitClaimWorksAfterRelease() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val video = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        assertEquals(video, fence.activeVideoEpoch.value)
        val ownerBefore = fence.liveOwner.value
        var busy = 0
        assertNull(fence.claimLiveTracker(detector, { error("Live reset active Video") }, {}, { true }, { busy++ }))
        assertEquals(1, busy)
        assertEquals(ownerBefore, fence.liveOwner.value)
        assertEquals(video, fence.current)
        assertEquals(detector, fence.detectorCurrent)
        assertEquals(9, fence.runIfCurrent(video) { 9 })
        fence.releaseVideoTracker(video - 1)
        assertEquals(video, fence.activeVideoEpoch.value)
        fence.releaseVideoTracker(video)
        assertNull(fence.activeVideoEpoch.value)
        val live = requireNotNull(fence.claimLiveTracker(detector, { true }, {}, { true }))
        assertNotEquals(video, fence.epochForOwner(live))
        assertEquals(detector, fence.detectorCurrent)
    }

    @Test fun queuedLiveCannotResetVideoThatWinsNativeMonitorFirst() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requesting = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val video = pool.submit<Long?> {
                fence.claimVideoTracker(detector, {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    true
                }, {}, { true })
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val live = pool.submit<Long?> {
                requesting.countDown()
                fence.claimLiveTracker(detector, { error("Live reset active Video") }, {}, { true }, { busy.countDown() })
            }
            assertTrue(requesting.await(3, TimeUnit.SECONDS))
            release.countDown()
            val epoch = requireNotNull(video.get(3, TimeUnit.SECONDS))
            assertNull(live.get(3, TimeUnit.SECONDS))
            assertTrue(busy.await(3, TimeUnit.SECONDS))
            assertEquals(epoch, fence.activeVideoEpoch.value)
            assertEquals(epoch, fence.current)
            assertEquals(5, fence.runIfCurrent(epoch) { 5 })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun exactReleaseCannotClearReplacementVideoAndDetectorFailureClearsLease() {
        val fence = ModelEpochFence()
        assertTrue(fence.transition(true, { true }, {}))
        val detector = requireNotNull(fence.detectorCurrent)
        val first = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        val replacement = requireNotNull(fence.claimVideoTracker(detector, { true }, {}, { true }))
        assertNotEquals(first, replacement)
        fence.releaseVideoTracker(first)
        assertEquals(replacement, fence.activeVideoEpoch.value)
        assertTrue(fence.transition(false, { true }, {}))
        assertEquals(replacement, fence.activeVideoEpoch.value)
        assertFalse(fence.transition(false, { false }, {}))
        assertNull(fence.activeVideoEpoch.value)
        assertTrue(fence.transition(true, { true }, {}))
        val newer = requireNotNull(fence.claimVideoTracker(fence.detectorCurrent, { true }, {}, { true }))
        fence.releaseVideoTracker(replacement)
        assertEquals(newer, fence.activeVideoEpoch.value)
        assertTrue(fence.transition(true, { true }, {}))
        assertNull(fence.activeVideoEpoch.value)
    }

}
