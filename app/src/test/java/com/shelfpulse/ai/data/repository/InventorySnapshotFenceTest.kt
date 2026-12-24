package com.shelfpulse.ai.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class InventorySnapshotFenceTest {
    // Exercise the actual process-fence contract without filesystem or Android
    // dependencies. Real Room/photo-link integration is checked on the emulator.
    @Test fun captureCannotObserveIntermediateCommittedSnapWithoutItsPendingPhoto() = runTest {
        val fence = InventorySnapshotFence()
        val committed = CompletableDeferred<Unit>()
        val attach = CompletableDeferred<Unit>()
        var sessionExists = false
        var photoPath: String? = null

        val save = launch {
            fence.withStableInventory {
                sessionExists = true
                committed.complete(Unit)
                attach.await()
                photoPath = "fixture-photo"
            }
        }
        committed.await()
        val capture = async(start = CoroutineStart.UNDISPATCHED) {
            fence.withStableInventory { sessionExists to photoPath }
        }

        assertTrue(sessionExists)
        assertNull(photoPath)
        assertFalse(capture.isCompleted)
        attach.complete(Unit)
        save.join()
        assertEquals(true to "fixture-photo", capture.await())
    }

    @Test fun captureBeforeSaveReturnsEarlierCompleteSnapshot() = runTest {
        val fence = InventorySnapshotFence()
        val reading = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        var sessionExists = false
        val capture = async {
            fence.withStableInventory {
                reading.complete(Unit)
                releaseRead.await()
                sessionExists
            }
        }
        reading.await()
        val save = launch(start = CoroutineStart.UNDISPATCHED) {
            fence.withStableInventory { sessionExists = true }
        }
        assertFalse(sessionExists)
        releaseRead.complete(Unit)
        assertFalse(capture.await())
        save.join()
        assertTrue(sessionExists)
    }

    @Test fun settledNoPhotoAndFailedOperationReleaseFence() = runTest {
        val fence = InventorySnapshotFence()
        var sessionExists = false
        var photoPath: String? = null
        fence.withStableInventory {
            sessionExists = true
            // The real save tolerates optional photo/link failure as a
            // committed inventory row with no attached photo.
        }
        assertEquals(true to null, fence.withStableInventory { sessionExists to photoPath })
        assertTrue(runCatching {
            fence.withStableInventory<Unit> { throw IOException("synthetic failure") }
        }.isFailure)
        assertTrue(fence.withStableInventory { sessionExists })
    }

    @Test fun cancelledCaptureWaiterDoesNotBlockLaterCapture() = runTest {
        val fence = InventorySnapshotFence()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val save = launch {
            fence.withStableInventory {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            fence.withStableInventory { error("Cancelled waiter must not enter") }
        }
        waiting.cancelAndJoin()
        release.complete(Unit)
        save.join()
        assertEquals("next", fence.withStableInventory { "next" })
    }
}
