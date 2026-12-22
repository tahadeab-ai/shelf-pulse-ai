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
}
