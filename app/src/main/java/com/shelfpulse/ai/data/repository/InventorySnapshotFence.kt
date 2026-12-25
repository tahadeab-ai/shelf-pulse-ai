package com.shelfpulse.ai.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-local publication boundary for a Snap session with an optional
 * photo. A portable capture observes either before the save or after the
 * photo-link attempt has settled, never the intermediate committed row.
 *
 * Acquire before Room or the catalog fence. This is non-reentrant; callers
 * must not invoke another fenced operation from inside their block. Capture
 * releases immediately after reading the bounded metadata, before export
 * stages photo bytes or encrypts/writes the archive.
 *
 * Cancellation/exception releases the lock. Confirmed saves retain their
 * existing outer NonCancellable scope; capture itself remains cancellable.
 */
internal class InventorySnapshotFence {
    private val mutex = Mutex()

    suspend fun <T> withStableInventory(block: suspend () -> T): T =
        mutex.withLock { block() }
}

internal val processInventorySnapshotFence = InventorySnapshotFence()
