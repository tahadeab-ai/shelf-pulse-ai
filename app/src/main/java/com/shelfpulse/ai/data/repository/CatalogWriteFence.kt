package com.shelfpulse.ai.data.repository

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Confirmation order is process-local, not wall-clock time. A pending Review
 * coroutine cannot survive process death. Across Activity/repository recreation
 * in this process, all writers share the same monotonic fence.
 */
internal data class CatalogConfirmation(val sequence: Long, val wallTimeMs: Long)

internal class CatalogWriteFence {
    private val next = AtomicLong()
    private val mutex = Mutex()
    private val latestCommitted = mutableMapOf<String, Long>()

    fun confirm(wallTimeMs: Long = System.currentTimeMillis()): CatalogConfirmation =
        CatalogConfirmation(next.incrementAndGet(), wallTimeMs)

    suspend fun commit(barcode: String, confirmation: CatalogConfirmation, write: suspend () -> Unit): Boolean =
        withContext(NonCancellable) {
            mutex.withLock {
                if (confirmation.sequence <= (latestCommitted[barcode] ?: 0L)) return@withLock false
                // A failed write must not fence out a valid older confirmation.
                // Keep the commit and its in-process acknowledgement together.
                write()
                latestCommitted[barcode] = confirmation.sequence
                true
            }
        }
}

internal val processCatalogWriteFence = CatalogWriteFence()
