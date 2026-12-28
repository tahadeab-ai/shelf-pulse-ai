package com.shelfpulse.ai.ui.screens

import org.junit.Assert.*
import org.junit.Test

class SnapCaptureAttemptTest {
    @Test
    fun oneCurrentRequestReportsFailureOnceThenAllowsExplicitRetry() {
        val attempts = SnapCaptureAttempt()
        var outcomes = 0
        val first = attempts.begin(42) { true }!!
        assertTrue(attempts.hasPending)
        assertNull(attempts.begin(42) { true })
        assertTrue(attempts.finish(first) { outcomes++; true })
        assertFalse(attempts.hasPending)
        assertFalse(attempts.finish(first) { outcomes++; true })

        val retry = attempts.begin(42) { true }!!
        assertNotSame(first, retry)
        assertEquals(42L, retry.ticket)
        assertFalse(attempts.finish(first) { outcomes++; true })
        assertTrue(attempts.hasPending)
        assertTrue(attempts.finish(retry) { outcomes++; true })
        assertEquals(2, outcomes)
        assertFalse(attempts.hasPending)
    }

    @Test
    fun synchronousSubmissionFailureConsumesCurrentTokenOnlyOnce() {
        val attempts = SnapCaptureAttempt()
        val first = attempts.begin(42) { true }!!
        var submissions = 0
        var failures = 0
        submitSnapCapture({
            submissions++
            throw IllegalStateException("synthetic submission")
        }, {
            assertTrue(attempts.finish(first) { failures++; true })
        })
        assertEquals(1, submissions)
        assertEquals(1, failures)
        assertFalse(attempts.hasPending)
        assertFalse(attempts.finish(first) { error("duplicate callback") })
        val retry = attempts.begin(42) { true }!!
        submitSnapCapture({ submissions++ }, { error("successful submission failed") })
        assertTrue(attempts.hasPending)
        assertTrue(attempts.finish(retry) { true })
        assertEquals(2, submissions)
    }

    @Test
    fun permissionBindingGenerationAndEpochInvalidationCannotTouchNewRequest() {
        val attempts = SnapCaptureAttempt()
        var permission = true
        var binding = 1
        var generation = 10L
        var epoch = 20L
        fun begin(): SnapCaptureAttempt.Token? {
            val capturedBinding = binding
            val capturedGeneration = generation
            val capturedEpoch = epoch
            return attempts.begin(capturedEpoch) {
                permission && binding == capturedBinding && generation == capturedGeneration &&
                    epoch == capturedEpoch
            }
        }
        val revoked = begin()!!
        permission = false
        assertTrue(attempts.retireIneligible())
        assertNull(begin())
        permission = true
        val replaced = begin()!!
        binding++
        val newBinding = begin()!!
        assertFalse(attempts.finish(revoked) { error("stale permission") })
        assertFalse(attempts.finish(replaced) { error("stale binding") })
        assertTrue(attempts.hasPending)

        generation++
        assertFalse(attempts.finish(newBinding) { error("stale draft") })
        val newDraft = begin()!!
        epoch++
        assertFalse(attempts.finish(newDraft) { error("stale epoch") })
        assertFalse(attempts.hasPending)
    }

    @Test
    fun pickerOrDisposalRetirementPreventsOldTerminalEffectAndPreservesNewOwner() {
        val attempts = SnapCaptureAttempt()
        val camera = attempts.begin(1) { true }!!
        attempts.retireCurrent()
        assertFalse(attempts.hasPending)
        val later = attempts.begin(2) { true }!!
        assertFalse(attempts.finish(camera) { error("old camera superseded picker") })
        assertTrue(attempts.hasPending)
        attempts.retireCurrent()
        assertFalse(attempts.finish(later) { error("retired screen completed") })
        assertFalse(attempts.hasPending)
    }

    @Test
    fun samePhotoTransfersOwnershipOnlyAfterProxyClosed() {
        val raw = Any()
        var closed = 0
        val recycled = mutableListOf<Any>()
        assertSame(raw, decodeSnapCapture({ raw }, { it }, { closed++ }, { recycled.add(it) }))
        assertEquals(1, closed)
        assertTrue(recycled.isEmpty())
    }

    @Test
    fun transformedPhotoReleasesOriginalAndTransfersOnlyNewPhoto() {
        val raw = Any()
        val rotated = Any()
        var closed = 0
        val recycled = mutableListOf<Any>()
        assertSame(rotated, decodeSnapCapture({ raw }, { rotated }, { closed++ }, { recycled.add(it) }))
        assertEquals(1, closed)
        assertEquals(listOf(raw), recycled)
    }

    @Test
    fun nullReadAndOrdinaryReadFailureAlwaysCloseWithoutTransform() {
        var closed = 0
        val recycled = mutableListOf<Any>()
        assertNull(decodeSnapCapture<Any>({ null }, { error("null transformed") },
            { closed++ }, { recycled.add(it) }))
        assertNull(decodeSnapCapture<Any>({ throw IllegalArgumentException("synthetic read") },
            { error("failed read transformed") }, { closed++ }, { recycled.add(it) }))
        assertEquals(2, closed)
        assertTrue(recycled.isEmpty())
    }

    @Test
    fun rotationFailureRecyclesOriginalAndClosesProxy() {
        val raw = Any()
        var closed = 0
        val recycled = mutableListOf<Any>()
        assertNull(decodeSnapCapture({ raw }, { throw IllegalStateException("synthetic rotate") },
            { closed++ }, { recycled.add(it) }))
        assertEquals(1, closed)
        assertEquals(listOf(raw), recycled)
    }

    @Test
    fun closeFailureDiscardsBothDistinctOrOneSharedPhoto() {
        val raw = Any()
        val rotated = Any()
        val recycled = mutableListOf<Any>()
        assertNull(decodeSnapCapture({ raw }, { rotated },
            { throw IllegalStateException("synthetic close") }, { recycled.add(it) }))
        assertEquals(listOf(raw, rotated), recycled)
        recycled.clear()
        assertNull(decodeSnapCapture({ raw }, { it },
            { throw IllegalStateException("synthetic close") }, { recycled.add(it) }))
        assertEquals(listOf(raw), recycled)
    }

    @Test
    fun fatalDecodeStillPropagatesAfterSingleCloseAndOwnedCleanup() {
        val raw = Any()
        val fatal = AssertionError("synthetic fatal")
        val recycled = mutableListOf<Any>()
        var closed = 0
        try {
            decodeSnapCapture({ raw }, { throw fatal }, {
                closed++
                throw IllegalStateException("synthetic ordinary close")
            }, { recycled.add(it) })
            fail("fatal decode must propagate")
        } catch (failure: AssertionError) {
            assertSame(fatal, failure)
        }
        assertEquals(1, closed)
        assertEquals(listOf(raw), recycled)
    }
}
