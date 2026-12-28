package com.shelfpulse.ai.ui.screens

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PhotoImportWorkerTest {
    @Test
    fun acceptedPhotoTransfersWithoutRecyclingAndNullOrOrdinaryFailureCanRetry() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val photo = Any()
        val recycled = mutableListOf<Any>()
        val outcomes = mutableListOf<Any?>()
        worker.decode(io, { photo }, { outcomes.add(it); true }, { false }, { recycled.add(it) })
        worker.decode<Any>(io, { null }, { outcomes.add(it); true }, { false }, { recycled.add(it) })
        worker.decode<Any>(io, { throw IllegalStateException("synthetic invalid provider") },
            { outcomes.add(it); true }, { false }, { recycled.add(it) })
        worker.decode(io, { photo }, { outcomes.add(it); true }, { false }, { recycled.add(it) })
        assertEquals(listOf(photo, null, null, photo), outcomes)
        assertTrue(recycled.isEmpty())
    }

    @Test
    fun staleDraftTokenCannotAcceptPhotoAndRecyclesExactlyOnce() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val gate = SnapCaptureAttempt()
        var generation = 10L
        val token = gate.begin(10) { generation == 10L }!!
        val photo = Any()
        val recycled = mutableListOf<Any>()
        var accepted = 0
        worker.decode(io, {
            generation++
            photo
        }, {
            gate.finish(token) { accepted++; true }
        }, { false }, { recycled.add(it) })
        assertEquals(0, accepted)
        assertFalse(gate.hasPending)
        assertEquals(listOf(photo), recycled)
        assertFalse(gate.finish(token) { error("duplicate stale terminal") })
    }

    @Test
    fun canceledAfterBlockingDecoderProducesPhotoNeverDeliversAndStillRecycles() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val photo = Any()
        val recycled = mutableListOf<Any>()
        lateinit var job: Job
        job = launch {
            worker.decode(io, {
                // Simulate disposal/cancellation while a synchronous provider
                // is returning its newly allocated, still unowned result.
                job.cancel()
                photo
            }, { throw AssertionError("Canceled import delivered") },
                { false }, { recycled.add(it) })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(photo), recycled)
    }

    @Test
    fun exceptionalDeliveryNeverRecyclesAnAlreadyOwnedUiPhoto() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val photo = Any()
        var uiPhoto: Any? = null
        val recycled = mutableListOf<Any>()
        try {
            worker.decode(io, { photo }, {
                uiPhoto = it
                throw IllegalStateException("synthetic terminal failure after ownership")
            }, { it === uiPhoto }, { recycled.add(it) })
            fail("Expected terminal failure")
        } catch (_: IllegalStateException) {
            assertSame(photo, uiPhoto)
        }
        assertTrue(recycled.isEmpty())

        val rejected = Any()
        try {
            worker.decode(io, { rejected }, { throw IllegalStateException("synthetic reject") },
                { it === uiPhoto }, { recycled.add(it) })
            fail("Expected rejected delivery")
        } catch (_: IllegalStateException) {
            assertEquals(listOf(rejected), recycled)
        }
    }

    @Test
    fun canceledBlockedProviderRemainsExclusiveUntilItActuallyReturns() = runBlocking {
        val worker = PhotoImportWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val photo = Any()
        val recycled = mutableListOf<Any>()
        val first = launch {
            worker.decode(load = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Synthetic provider did not release" }
                photo
            }, deliver = { throw AssertionError("Canceled provider delivered") },
                isAlreadyOwned = { false }, recycle = { recycled.add(it) })
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            first.cancel()
            var busyReported = false
            worker.decode<Any>(
                load = { throw AssertionError("Second provider opened while first still blocked") },
                deliver = { assertNull(it); busyReported = true; true },
                isAlreadyOwned = { false },
                recycle = { recycled.add(it) }
            )
            assertTrue(busyReported)
        } finally {
            release.countDown()
        }
        first.join()
        assertTrue(first.isCancelled)
        assertEquals(listOf(photo), recycled)

        val fresh = Any()
        var accepted: Any? = null
        worker.decode(load = { fresh }, deliver = { accepted = it; true },
            isAlreadyOwned = { false }, recycle = { recycled.add(it) })
        assertSame(fresh, accepted)
        assertEquals(listOf(photo), recycled)
    }

    @Test
    fun currentOrdinaryDeliveryFailureReportsOnceAndRecyclesButStaleFailureDoesNotReport() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        var current = true
        var errors = 0
        val rejected = Any()
        val stale = Any()
        val recycled = mutableListOf<Any>()
        worker.decode(io, { rejected }, { photo ->
            completePhotoImport(photo, { current },
                { throw IllegalStateException("synthetic current terminal failure") },
                { false }, { errors++ })
        }, { false }, { recycled.add(it) })
        assertEquals(1, errors)
        assertEquals(listOf(rejected), recycled)
        worker.decode(io, { stale }, { photo ->
            completePhotoImport(photo, { current }, {
                current = false
                throw IllegalStateException("synthetic draft retired during delivery")
            }, { false }, { errors++ })
        }, { false }, { recycled.add(it) })
        assertEquals(1, errors)
        assertEquals(listOf(rejected, stale), recycled)
    }

    @Test
    fun ordinaryFailureAfterUiOwnershipNeverReportsOrRecyclesTransferredPhoto() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val photo = Any()
        var uiPhoto: Any? = null
        var errors = 0
        val recycled = mutableListOf<Any>()
        worker.decode(io, { photo }, { candidate ->
            completePhotoImport(candidate, { uiPhoto == null }, {
                uiPhoto = it
                throw IllegalStateException("synthetic failure after handoff")
            }, { it === uiPhoto }, { errors++ })
        }, { it === uiPhoto }, { recycled.add(it) })
        assertSame(photo, uiPhoto)
        assertEquals(0, errors)
        assertTrue(recycled.isEmpty())
    }

    @Test
    fun terminalCancellationIsNotReportedAsRecoverableProviderFailure() = runTest {
        val worker = PhotoImportWorker()
        val io = StandardTestDispatcher(testScheduler)
        val photo = Any()
        var errors = 0
        val recycled = mutableListOf<Any>()
        try {
            worker.decode(io, { photo }, { candidate ->
                completePhotoImport(candidate, { true }, {
                    throw CancellationException("synthetic delivery cancellation")
                }, { false }, { errors++ })
            }, { false }, { recycled.add(it) })
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(0, errors)
            assertEquals(listOf(photo), recycled)
        }
    }
}
