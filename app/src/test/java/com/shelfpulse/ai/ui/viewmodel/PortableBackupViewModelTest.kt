package com.shelfpulse.ai.ui.viewmodel

import android.net.Uri
import com.shelfpulse.ai.data.backup.BackupCapacityException
import com.shelfpulse.ai.data.backup.BackupCapacityKind
import com.shelfpulse.ai.data.backup.BackupCapacityLimit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PortableBackupViewModelTest {
    private class Handle : BackupExportHandle {
        override val counts = BackupCounts(2, 3, 4, 1)
        var closes = 0
        var failClose = false
        override fun close() {
            closes++
            if (failClose) error("Synthetic cleanup failure")
        }
    }
    private class Fake : BackupOperations {
        val handle = Handle()
        var prepares = 0
        var cleanupFailed = false
        var failPreparation = false
        var capacityFailure: BackupCapacityLimit? = null
        override fun hasCleanupFailure() = cleanupFailed
        var wait: CompletableDeferred<Unit>? = null
        override suspend fun prepareExport(passphrase: CharArray): BackupExportHandle {
            prepares++
            wait?.let { withContext(NonCancellable) {
                it.await()
                if (failPreparation) cleanupFailed = true
            } }
            if (failPreparation) {
                cleanupFailed = true
                error("Synthetic preparation cleanup failure")
            }
            capacityFailure?.let { throw BackupCapacityException(it) }
            return handle
        }
        override suspend fun writeExport(uri: Uri, handle: BackupExportHandle) { error("unexpected write") }
        override suspend fun prepareImport(uri: Uri, passphrase: CharArray): BackupImportHandle = error("unexpected import")
        override suspend fun restore(handle: BackupImportHandle) { error("unexpected restore") }
    }

    @Test fun duplicateWorkRejectedAndPassphrasesWiped() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake()
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        val first = "long-passphrase".toCharArray()
        val duplicate = "second-passphrase".toCharArray()
        owner.prepareExport(first)
        owner.prepareExport(duplicate)
        assertTrue(duplicate.all { it == '\u0000' })
        assertFalse(owner.requestImportPicker())
        runCurrent()
        assertTrue(first.all { it == '\u0000' })
        assertEquals(1, fake.prepares)
        assertEquals(BackupPhase.EXPORT_READY, owner.state.value.phase)
        assertTrue(owner.requestExportPicker())
        assertFalse(owner.requestExportPicker())
        owner.exportPickerResult(null)
        assertEquals(BackupPhase.EXPORT_READY, owner.state.value.phase)
        assertEquals(0, fake.handle.closes)
        assertTrue(owner.discard())
        runCurrent()
        assertEquals(BackupPhase.IDLE, owner.state.value.phase)
        assertEquals(1, fake.handle.closes)
        owner.retire()
        runCurrent()
        assertEquals(1, fake.handle.closes)
    }

    @Test fun retiredOwnerNeverClosesHandleWhileWorkerStillDraining() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { wait = CompletableDeferred() }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        val secret = "long-passphrase".toCharArray()
        owner.prepareExport(secret)
        runCurrent()
        owner.retire()
        runCurrent()
        assertEquals(0, fake.handle.closes)
        assertFalse(owner.requestImportPicker())
        fake.wait!!.complete(Unit)
        runCurrent()
        assertTrue(secret.all { it == '\u0000' })
        // Fake deliberately returns a handle despite cancellation.
        assertEquals(1, fake.handle.closes)
    }

    @Test fun explicitCancelWaitsForActualWorkerBeforeAdmittingAnotherOperation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { wait = CompletableDeferred() }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        val secret = "long-passphrase".toCharArray()
        owner.prepareExport(secret)
        runCurrent()
        assertTrue(owner.cancelWork())
        runCurrent()
        assertEquals(BackupPhase.CLEANING, owner.state.value.phase)
        assertFalse(owner.requestImportPicker())
        assertEquals(0, fake.handle.closes)
        fake.wait!!.complete(Unit)
        runCurrent()
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(1, fake.handle.closes)
        assertEquals(BackupPhase.COMPLETE, owner.state.value.phase)
        assertEquals(BackupNotice.CANCELLED, owner.state.value.notice)
        owner.retire()
        runCurrent()
        assertEquals(1, fake.handle.closes)
    }

    @Test fun preparationCleanupFailureIsStickyEvenAfterGenericError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { failPreparation = true }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        owner.prepareExport("long-passphrase".toCharArray())
        runCurrent()
        assertEquals(BackupPhase.IDLE, owner.state.value.phase)
        assertEquals(BackupNotice.CLEANUP_WARNING, owner.state.value.notice)
        assertTrue(owner.state.value.cleanupWarning)
        assertFalse(owner.requestImportPicker())
        val secret = "another-passphrase".toCharArray()
        owner.prepareExport(secret)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(1, fake.prepares)
        owner.retire()
        runCurrent()
    }

    @Test fun preparationCleanupFailureSurvivesCancellationMaskingOriginalError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { wait = CompletableDeferred(); failPreparation = true }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        owner.prepareExport("long-passphrase".toCharArray())
        runCurrent()
        assertTrue(owner.cancelWork())
        runCurrent()
        fake.wait!!.complete(Unit)
        runCurrent()
        assertEquals(BackupPhase.COMPLETE, owner.state.value.phase)
        assertTrue(owner.state.value.cleanupWarning)
        assertTrue(owner.discard())
        runCurrent()
        assertEquals(BackupNotice.CLEANUP_WARNING, owner.state.value.notice)
        assertFalse(owner.requestImportPicker())
        owner.retire()
        runCurrent()
    }

    @Test fun finalRetirementDuringCancellationStillJoinsOriginalWorker() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { wait = CompletableDeferred() }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        owner.prepareExport("long-passphrase".toCharArray())
        runCurrent()
        assertTrue(owner.cancelWork())
        // Retire even before the cancellation-cleanup job starts.
        owner.retire()
        runCurrent()
        assertEquals(0, fake.handle.closes)
        fake.wait!!.complete(Unit)
        runCurrent()
        assertEquals(1, fake.handle.closes)
    }

    @Test fun cancelledExportWithReturnedHandleAndFailedCloseBlocksNextBackup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = Fake().apply { wait = CompletableDeferred(); handle.failClose = true }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        val first = "long-passphrase".toCharArray()
        owner.prepareExport(first)
        runCurrent()
        assertTrue(owner.cancelWork())
        runCurrent()
        fake.wait!!.complete(Unit)
        runCurrent()
        assertEquals(1, fake.handle.closes)
        assertTrue(first.all { it == '\u0000' })
        assertTrue(owner.state.value.cleanupWarning)
        assertTrue(owner.discard())
        runCurrent()
        assertEquals(BackupNotice.CLEANUP_WARNING, owner.state.value.notice)
        val second = "another-passphrase".toCharArray()
        owner.prepareExport(second)
        assertTrue(second.all { it == '\u0000' })
        assertEquals(1, fake.prepares)
        assertFalse(owner.requestImportPicker())
        owner.retire()
        runCurrent()
    }


    @Test fun limitDenialShowsSafeDetailsWithoutArchiveAndCanRetryAfterResolution() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val limit = BackupCapacityLimit(BackupCapacityKind.SESSIONS, 10_001, 10_000)
        val fake = Fake().apply { capacityFailure = limit }
        val owner = PortableBackupViewModel(fake, CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
        val secret = "synthetic-passphrase".toCharArray()
        owner.prepareExport(secret)
        runCurrent()
        assertEquals(BackupPhase.IDLE, owner.state.value.phase)
        assertEquals(BackupNotice.CAPACITY_LIMIT, owner.state.value.notice)
        assertEquals(limit, owner.state.value.capacityLimit)
        assertNull(owner.state.value.counts)
        assertTrue(secret.all { it == '\u0000' })
        assertFalse(owner.requestExportPicker())
        assertEquals(0, fake.handle.closes)
        fake.capacityFailure = null
        owner.prepareExport("synthetic-passphrase".toCharArray())
        runCurrent()
        assertEquals(BackupPhase.EXPORT_READY, owner.state.value.phase)
        assertNull(owner.state.value.capacityLimit)
        assertTrue(owner.discard())
        runCurrent()
        assertEquals(1, fake.handle.closes)
        owner.retire()
        runCurrent()
    }
}
