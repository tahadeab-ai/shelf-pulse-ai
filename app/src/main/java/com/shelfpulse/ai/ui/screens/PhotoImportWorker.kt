package com.shelfpulse.ai.ui.screens

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One actual provider/decode operation across Snap screens. Never wait on Main
 * or queue another potentially blocked provider read. Cancellation revokes the
 * caller, not a claim that a provider's synchronous read can be interrupted.
 */
internal class PhotoImportWorker {
    private val providerBusy = AtomicBoolean(false)

    /**
     * The decoder owns a non-null result until the Main caller explicitly
     * accepts it. A holder spans the dispatch boundary so prompt coroutine
     * cancellation cannot lose a result produced by a blocking decoder.
     * isAlreadyOwned protects a bitmap handed to the UI even on an exceptional
     * terminal path. The caller's delivery/recycler run on its own context.
     */
    suspend fun <T : Any> decode(
        io: CoroutineDispatcher = Dispatchers.IO,
        load: () -> T?,
        deliver: (T?) -> Boolean,
        isAlreadyOwned: (T) -> Boolean,
        recycle: (T) -> Unit
    ) {
        val owned = AtomicReference<T?>(null)
        var accepted = false
        try {
            withContext(io) {
                if (!providerBusy.compareAndSet(false, true)) return@withContext
                try {
                    owned.set(try {
                        load()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    })
                } finally {
                    providerBusy.set(false)
                }
            }
            accepted = deliver(owned.get())
        } finally {
            owned.getAndSet(null)?.let {
                if (!accepted && !isAlreadyOwned(it)) recycle(it)
            }
        }
    }
}

/**
 * Ordinary delivery failure is recoverable only for the exact still-current
 * draft. A photo already transferred to the UI stays owned there, even if
 * the accepting operation threw after transfer.
 */
internal fun <T : Any> completePhotoImport(
    photo: T?,
    isCurrent: () -> Boolean,
    accept: (T) -> Boolean,
    isAlreadyOwned: (T) -> Boolean,
    onFailure: () -> Unit
): Boolean {
    if (!isCurrent()) return false
    if (photo == null) {
        onFailure()
        return false
    }
    return try {
        accept(photo)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (isAlreadyOwned(photo)) true else {
            if (isCurrent()) onFailure()
            false
        }
    }
}

internal val snapPhotoImportWorker = PhotoImportWorker()
