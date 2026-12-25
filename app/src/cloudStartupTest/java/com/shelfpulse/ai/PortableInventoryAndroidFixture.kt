package com.shelfpulse.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.room.Room
import com.shelfpulse.ai.data.backup.*
import com.shelfpulse.ai.data.db.*
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.data.repository.processCatalogWriteFence
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyUiState
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Isolated actual Android Room and JCA fixture, never the installed inventory. */
internal object PortableInventoryAndroidFixture {
    suspend fun verify(app: Context) = withContext(Dispatchers.IO) {
        check(app.packageName == "com.shelfpulse.ai.emulator")
        verifyPendingPhotoFence(app)
        verifyInterruptedPhotoAndProtectedDeletion(app)
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "portable-qa-").toFile()
        val sourceFiles = File(root, "source-files").apply { mkdir() }
        val targetFiles = File(root, "target-files").apply { mkdir() }
        val stage = File(root, "staging").apply { mkdir() }
        val source = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        val passphrase = "عبارة مرور اختبارية آمنة".toCharArray()
        try {
            // Synthetic bytes, not a real user's photo. Test retention exactly.
            val originalPhoto = byteArrayOf(1, 8, 9, 7, 3, 5)
            val photo = File(sourceFiles, "session_photos/session_12.jpg").apply {
                check(parentFile!!.mkdir())
                writeBytes(originalPhoto)
            }
            val dao = source.portableInventoryDao()
            dao.insertRestoreSession(InventorySessionEntity(
                id = 12, timestamp = 42, shelfLocation = "رف المياه", totalCount = 2,
                operatorNotes = "جرد تجريبي", mode = "SNAP", rawBoxCount = 3, mergedBoxCount = 2,
                tileCount = 1, durationMs = 17, barcode = "1234", productName = "ماء",
                expectedStock = 4, unitPrice = 3.5, depthMultiplier = 2, photoPath = photo.absolutePath,
                syncStatus = "HELD", syncConnectionId = "fixture-binding", syncRecipientLabel = "fixture-recipient"
            ))
            dao.insertRestoreSession(InventorySessionEntity(
                id = 21, timestamp = 43, shelfLocation = "رف فارغ", totalCount = 0,
                operatorNotes = "", mode = "SNAP"
            ))
            val embedding = byteArrayOf(7, 1, 9)
            dao.insertRestoreRecords(listOf(ShelfScanRecordEntity(
                id = 32, sessionId = 12, x1 = .1f, y1 = .2f, x2 = .5f, y2 = .6f,
                confidence = .7f, classId = 3, trackId = 4, isManual = true,
                skuId = "1234", embeddingBlob = embedding
            )))
            dao.insertRestoreCatalog(listOf(ProductCatalogEntity("1234", "ماء", "علامة", 4, 3.5, 44)))
            dao.insertRestoreUncertainty(SyncUncertainRecipientEntity(12, "fixture-private-key", "fixture-private-label"))

            // Simulate previously deleted local IDs and a stale History/worker
            // handle. Imported archive IDs must not resurrect those identities.
            val targetDao = target.portableInventoryDao()
            targetDao.insertRestoreSession(InventorySessionEntity(
                id = 12, timestamp = 7, shelfLocation = "Deleted old fixture", totalCount = 1,
                operatorNotes = "", mode = "SNAP", syncStatus = "UNCERTAIN"
            ))
            targetDao.insertRestoreSession(InventorySessionEntity(
                id = 21, timestamp = 8, shelfLocation = "Deleted held fixture", totalCount = 1,
                operatorNotes = "", mode = "SNAP", syncStatus = "HELD"
            ))
            targetDao.insertRestoreRecords(listOf(ShelfScanRecordEntity(
                id = 32, sessionId = 12, x1 = .1f, y1 = .2f, x2 = .5f, y2 = .6f,
                confidence = .7f, classId = 3
            )))
            target.inventoryDao().deleteSession(12)
            target.inventoryDao().deleteSession(21)
            assertEquals(0L, targetDao.countRestoreSessions())
            assertEquals(0L, targetDao.countRestoreRecords())

            // Startup helper must not allocate a missing photo namespace.
            assertFalse(File(targetFiles, RestoredInventoryPhotoFolder.ROOT_NAME).exists())
            RoomPortableInventoryRestore(target, targetFiles).reconcileUnreferencedPhotos()
            assertFalse(File(targetFiles, RestoredInventoryPhotoFolder.ROOT_NAME).exists())
            val captured = RoomPortableInventoryCapture(source).captureRows()
            assertEquals(listOf(12L, 21L), captured.sessions.map { it.id })
            assertTrue(captured.sessions.first().priorDeliveryPossible)
            assertFalse(captured.sessions.last().priorDeliveryPossible)
            assertEquals(mapOf(12L to photo.absolutePath), captured.sourcePhotos)
            val encrypted = RoomPortableInventoryExport(source, sourceFiles, stage).prepare(passphrase).use {
                assertEquals(2, it.sessions)
                assertEquals(1, it.records)
                assertEquals(1, it.catalog)
                assertEquals(1, it.photos)
                ByteArrayOutputStream().also { output -> it.copyTo(output) }.toByteArray()
            }
            val tampered = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            assertTrue(runCatching {
                PortableInventoryImport.prepareInPrivateRoot(stage, ByteArrayInputStream(tampered), passphrase).close()
            }.isFailure)
            assertEquals(0L, target.portableInventoryDao().countRestoreSessions())
            PortableInventoryImport.prepareInPrivateRoot(stage, ByteArrayInputStream(encrypted), passphrase).use { prepared ->
                val restore = RoomPortableInventoryRestore(target, targetFiles)
                assertTrue(runCatching { restore.restoreConfirmed(prepared, false) }.isFailure)
                assertEquals(0L, target.portableInventoryDao().countRestoreSessions())
                val count = restore.restoreConfirmed(prepared, true)
                assertEquals(2, count.sessions)
                assertEquals(1, count.records)
                assertEquals(1, count.catalog)
                assertEquals(1, count.photos)
                val restoredRows = targetDao.captureSessions()
                val firstId = restoredRows.single { it.shelfLocation == "رف المياه" }.id
                val secondId = restoredRows.single { it.shelfLocation == "رف فارغ" }.id
                assertTrue(firstId > 21L && secondId > firstId)
                val first = requireNotNull(target.inventoryDao().getSessionWithUncertainty(firstId))
                val second = requireNotNull(target.inventoryDao().getSessionWithUncertainty(secondId))
                assertNull(target.inventoryDao().getSessionById(12))
                assertNull(target.inventoryDao().getSessionById(21))
                // Stale reviewed state HELD/null/0 would match the restored
                // row if the old ID had been reused; none of these may act.
                assertEquals(0, target.inventoryDao().queueForSync(21, "stale-binding", "stale-recipient", "HELD", null, 0L))
                target.inventoryDao().updatePhotoPath(12, "stale-path")
                target.inventoryDao().deleteSession(12)
                target.inventoryDao().deleteSession(21)
                assertEquals(2L, targetDao.countRestoreSessions())
                assertEquals("HELD", target.inventoryDao().getSessionById(secondId)?.syncStatus)
                assertEquals(first.session.photoPath, target.inventoryDao().getSessionById(firstId)?.photoPath)
                assertEquals("رف المياه", first.session.shelfLocation)
                assertEquals(2, first.session.depthMultiplier)
                assertEquals("UNCERTAIN", first.session.syncStatus)
                assertEquals("HELD", second.session.syncStatus)
                assertNull(first.session.syncConnectionId)
                assertNull(first.session.syncRecipientLabel)
                assertNull(first.session.lastSyncedAt)
                assertEquals(0L, first.session.syncRevision)
                assertEquals(UNKNOWN_SYNC_CONNECTION, first.uncertainRecipients.single().connectionKey)
                assertNull(first.uncertainRecipients.single().recipientLabel)
                assertEquals(firstId, first.uncertainRecipients.single().sessionId)
                assertTrue(second.uncertainRecipients.isEmpty())
                val newPhoto = File(requireNotNull(first.session.photoPath))
                assertTrue(newPhoto.toPath().startsWith(targetFiles.toPath()))
                assertArrayEquals(originalPhoto, newPhoto.readBytes())
                assertEquals("session_${firstId}.jpg", newPhoto.name)
                val record = target.inventoryDao().getRecordsForSession(firstId).single()
                assertTrue(record.id > 32L)
                assertEquals(firstId, record.sessionId)
                assertTrue(target.inventoryDao().getRecordsForSession(12).isEmpty())
                assertEquals(.1f, record.x1, 0f)
                assertEquals(.2f, record.y1, 0f)
                assertEquals(.5f, record.x2, 0f)
                assertEquals(.6f, record.y2, 0f)
                assertEquals(.7f, record.confidence, 0f)
                assertEquals(4, record.trackId)
                assertTrue(record.isManual)
                assertArrayEquals(embedding, record.embeddingBlob)
                assertEquals("ماء", target.portableInventoryDao().captureCatalog().single().name)
                assertTrue(runCatching { restore.restoreConfirmed(prepared, true) }.isFailure)
                assertEquals(2L, target.portableInventoryDao().countRestoreSessions())
                assertArrayEquals(originalPhoto, newPhoto.readBytes())
                assertTrue(target.inventoryDao().getPendingSyncSessions().isEmpty())
                // Fresh photo naming remains readable through a later encrypted export.
                RoomPortableInventoryExport(target, targetFiles, stage).prepare(passphrase).use {
                    assertEquals(1, it.photos)
                }
                android.util.Log.i("ShelfPulseSyncQA", "portable_restore_fresh_local_identity_verified")
                verifyRestoreOrphanReconciliation(target, targetFiles, newPhoto, originalPhoto)
            }
            assertArrayEquals(originalPhoto, photo.readBytes())
            // Existing capture row with missing photo must fail export entirely.
            check(photo.delete())
            assertTrue(runCatching {
                RoomPortableInventoryExport(source, sourceFiles, stage).prepare(passphrase).close()
            }.isFailure)
            assertEquals(2L, source.portableInventoryDao().countRestoreSessions())
            android.util.Log.i("ShelfPulseSyncQA", "portable_inventory_roundtrip_verified")
        } finally {
            passphrase.fill('\u0000')
            source.close()
            target.close()
            check(root.deleteRecursively())
        }
    }

    /** Real isolated Room claim/delete order and startup normal-file preservation. */
    private suspend fun verifyInterruptedPhotoAndProtectedDeletion(app: Context) {
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "portable-delete-qa-").toFile()
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        try {
            val dao = db.inventoryDao()
            val repository = InventoryRepository(dao, db.productCatalogDao(), db, root)
            val id = dao.insertSession(InventorySessionEntity(
                timestamp = 1, shelfLocation = "Synthetic interrupted", totalCount = 1,
                operatorNotes = "", mode = "SNAP", syncStatus = "HELD"
            ))
            val normal = File(root, "session_photos").apply { check(mkdir()) }
            val pending = File(normal, "session_${id}.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val orphan = File(normal, "session_999999.jpg").apply { writeBytes(byteArrayOf(8)) }
            repository.reconcileUnreferencedSessionPhotos()
            assertArrayEquals(byteArrayOf(1, 2, 3), pending.readBytes())
            assertFalse(orphan.exists())
            assertNull(dao.getSessionById(id)?.photoPath)
            assertTrue(RoomPortableInventoryCapture(db).captureRows().sourcePhotos.isEmpty())

            fun fixture(status: String) = InventorySessionEntity(timestamp = 2, shelfLocation = "Synthetic delivery",
                totalCount = 1, operatorNotes = "", mode = "SNAP", syncStatus = status,
                syncConnectionId = "fixture-binding", syncRecipientLabel = "fixture-recipient")
            val sending = dao.insertSession(fixture("QUEUED"))
            assertEquals(1, dao.claimQueuedSync(sending, "fixture-binding", "fixture-recipient", 0))
            assertEquals(SessionDeletionOutcome.PROTECTED, repository.deleteSession(sending))
            assertEquals("SENDING", dao.getSessionById(sending)?.syncStatus)
            assertEquals(1, dao.finishBoundSync(sending, "fixture-binding", 1, "UNCERTAIN", null))
            assertEquals(SessionDeletionOutcome.PROTECTED, repository.deleteSession(sending))
            val uncertain = requireNotNull(dao.getSessionWithUncertainty(sending))
            assertEquals(1, uncertain.uncertainRecipients.size)
            // The earlier ledger survives another successful delivery.
            assertEquals(1, dao.queueForSync(sending, "new-binding", "new-recipient", "UNCERTAIN", "fixture-binding", 2))
            assertEquals(1, dao.claimQueuedSync(sending, "new-binding", "new-recipient", 3))
            assertEquals(1, dao.finishBoundSync(sending, "new-binding", 4, "SYNCED", 9))
            assertEquals(SessionDeletionOutcome.PROTECTED, repository.deleteSession(sending))
            assertEquals(1, dao.getSessionWithUncertainty(sending)?.uncertainRecipients?.size)

            // A defensive fallback for malformed/legacy FAILED rows is not
            // an actual ledger row; neither settlement nor deletion is safe.
            val fallback = dao.insertSession(fixture("FAILED"))
            val fallbackRow = requireNotNull(repository.getSessionById(fallback))
            assertTrue(fallbackRow.syncUncertainRecipients.isEmpty())
            assertEquals(1, fallbackRow.unresolvedSyncRecipients.size)
            assertFalse(repository.settleRecipient(fallbackRow, fallbackRow.unresolvedSyncRecipients.single(), true, false))
            assertEquals(SessionDeletionOutcome.PROTECTED, repository.deleteSession(fallback))
            assertEquals("FAILED", repository.getSessionById(fallback)?.syncStatus)
            // Explicit reconciliation is independently scoped to one ledger entry.
            val manual = dao.insertSession(fixture("UNCERTAIN"))
            dao.insertUncertainRecipient(SyncUncertainRecipientEntity(manual, "fixture-binding", "fixture-recipient"))
            dao.insertUncertainRecipient(SyncUncertainRecipientEntity(manual, UNKNOWN_SYNC_CONNECTION, null))
            val before = requireNotNull(repository.getSessionById(manual))
            val known = before.syncUncertainRecipients.single { it.connectionId != null }
            val unknown = before.syncUncertainRecipients.single { it.connectionId == null }
            assertFalse(repository.settleRecipient(before, known, false, false))
            assertFalse(repository.settleRecipient(before, known.copy(recipientLabel = "wrong"), true, false))
            assertFalse(repository.settleRecipient(before, unknown, true, false))
            assertTrue(repository.settleRecipient(before, known, true, false))
            assertFalse(repository.settleRecipient(before, unknown, true, true))
            val partial = requireNotNull(repository.getSessionById(manual))
            assertEquals("UNCERTAIN", partial.syncStatus)
            assertEquals(listOf(unknown), partial.syncUncertainRecipients)
            assertEquals(1L, partial.syncSettlementCount)
            assertEquals(SessionDeletionOutcome.PROTECTED, repository.deleteSession(manual))
            assertTrue(repository.settleRecipient(partial, unknown, true, true))
            val settled = requireNotNull(repository.getSessionById(manual))
            assertEquals("HELD", settled.syncStatus)
            assertNull(settled.lastSyncedAt)
            assertEquals(2L, settled.syncSettlementCount)
            assertTrue(settled.unresolvedSyncRecipients.isEmpty())
            assertTrue(dao.getPendingSyncSessions().none { it.id == manual })
            val portable = RoomPortableInventoryCapture(db).captureRows().sessions.single { it.id == manual }
            assertTrue(portable.priorDeliveryPossible)
            assertEquals(UNKNOWN_SYNC_CONNECTION, portable.restoredUncertainty(999L)?.connectionKey)

            // Explicitly requeue a later delivery to the same recipient; its
            // new uncertainty is not settled by the old acknowledgement.
            assertEquals(1, dao.queueForSync(manual, "fixture-binding", "fixture-recipient",
                settled.syncStatus, settled.syncConnectionId, settled.syncRevision))
            val queuedManual = requireNotNull(repository.getSessionById(manual))
            dao.insertUncertainRecipient(SyncUncertainRecipientEntity(manual, "fixture-binding", "fixture-recipient"))
            val queuedWithLedger = requireNotNull(repository.getSessionById(manual))
            assertFalse(repository.settleRecipient(queuedWithLedger, known, true, false))
            assertEquals(1, dao.claimQueuedSync(manual, "fixture-binding", "fixture-recipient", queuedManual.syncRevision))
            val sendingManual = requireNotNull(repository.getSessionById(manual))
            assertFalse(repository.settleRecipient(sendingManual, known, true, false))
            assertEquals(1, dao.finishBoundSync(manual, "fixture-binding", sendingManual.syncRevision, "UNCERTAIN", null))
            val later = requireNotNull(repository.getSessionById(manual))
            assertEquals(2L, later.syncSettlementCount)
            assertEquals(listOf(known), later.syncUncertainRecipients)
            assertTrue(repository.settleRecipient(later, known, true, false))
            assertEquals(3L, repository.getSessionById(manual)?.syncSettlementCount)
            assertEquals(SessionDeletionOutcome.DELETED, repository.deleteSession(manual))
            assertEquals(0L, db.portableInventoryDao().countRestoreSettlements())
            android.util.Log.i("ShelfPulseSyncQA", "recipient_settlement_cas_and_archive_verified")

            // Deletion first wins the same DB ownership boundary; a stale
            // queued worker cannot acquire a row that no longer exists.
            val queued = dao.insertSession(fixture("QUEUED"))
            assertEquals(SessionDeletionOutcome.DELETED, repository.deleteSession(queued))
            assertEquals(0, dao.claimQueuedSync(queued, "fixture-binding", "fixture-recipient", 0))
            assertEquals(SessionDeletionOutcome.MISSING, repository.deleteSession(queued))
            android.util.Log.i("ShelfPulseSyncQA", "portable_interrupted_photo_delete_ownership_verified")
        } finally {
            db.close()
            check(root.deleteRecursively())
        }
    }

    /** Actual Snap save/capture concurrency; the READY bitmap is a synthetic
     * review fixture, not a claim of native inference or camera accuracy. */
    private suspend fun verifyPendingPhotoFence(app: Context) = coroutineScope {
        val root = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "portable-pending-photo-qa-").toFile()
        val files = File(root, "files").apply { check(mkdir()) }
        val stage = File(root, "staging").apply { check(mkdir()) }
        val db = Room.inMemoryDatabaseBuilder(app, ShelfPulseDatabase::class.java).build()
        // The real SessionPhotoStore only sees the isolated private root.
        val photoContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
        }
        val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val barcode = "fixture-pending-${UUID.randomUUID()}"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val captureEntered = CompletableDeferred<Unit>()
        val saveDone = CompletableDeferred<Long>()
        val passphrase = "synthetic pending photo fixture".toCharArray()
        var admitted = false
        var vm: SnapVerifyViewModel? = null
        var captureJob: Deferred<CapturedInventoryRows>? = null
        // The real catalog process fence is independent of the inventory
        // snapshot fence. Hold before Snap confirmation so the actual row
        // transaction completes, then the save waits before photo linking.
        val catalogHold = async(Dispatchers.IO) {
            processCatalogWriteFence.commit(barcode, processCatalogWriteFence.confirm()) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            withTimeout(5_000) { entered.await() }
            withContext(Dispatchers.Main) {
                val owner = SnapVerifyViewModel(ShelfPulseNativeEngine(),
                    InventoryRepository(db.inventoryDao(), db.productCatalogDao()))
                vm = owner
                @Suppress("UNCHECKED_CAST")
                val state = SnapVerifyViewModel::class.java.getDeclaredField("_uiState")
                    .apply { isAccessible = true }.get(owner) as MutableStateFlow<SnapVerifyUiState>
                state.value = SnapVerifyUiState(generation = 1L, capturedBitmap = bitmap,
                    scanStatus = PhotoScanStatus.READY)
                owner.addManualMarker(0.5f, 0.5f)
                owner.linkSku(barcode, "Synthetic review", "", 1, 1.0)
                admitted = owner.saveSession("QA pending photo", "", initialSyncStatus = "HELD",
                    context = photoContext) { saveDone.complete(it) }
                check(admitted)
            }
            val dao = db.portableInventoryDao()
            // Observe a real committed Room row and record before release.
            val row = withTimeout(10_000) {
                var pending = dao.captureSessions().singleOrNull()
                while (pending == null) {
                    delay(25)
                    pending = dao.captureSessions().singleOrNull()
                }
                requireNotNull(pending)
            }
            assertEquals("QA pending photo", row.shelfLocation)
            assertNull(row.photoPath)
            assertEquals(1L, dao.countRestoreRecords())
            assertFalse(saveDone.isCompleted)
            assertFalse(File(files, "session_photos/session_${row.id}.jpg").exists())

            // UNDISPATCHED starts the actual production capture in this IO
            // scope before returning, until it suspends on the held fence.
            val capture = async(start = CoroutineStart.UNDISPATCHED) {
                captureEntered.complete(Unit)
                RoomPortableInventoryCapture(db).captureRows()
            }
            captureJob = capture
            withTimeout(2_000) { captureEntered.await() }
            assertFalse("Capture must wait while a confirmed photo is not linked",
                withTimeoutOrNull(1_000) { capture.await(); true } ?: false)
            assertFalse(capture.isCompleted)
            // Room itself is available: a separate direct read still observes
            // the pending row. The production capture must not expose it yet.
            val stillPending = withTimeout(3_000) { dao.captureSessions().single() }
            assertEquals(row.id, stillPending.id)
            assertNull(stillPending.photoPath)
            assertFalse(saveDone.isCompleted)

            release.complete(Unit)
            assertTrue(withTimeout(5_000) { catalogHold.await() })
            val savedId = withTimeout(10_000) { saveDone.await() }
            assertEquals(row.id, savedId)
            val captured = withTimeout(10_000) { capture.await() }
            val photoPath = requireNotNull(captured.sourcePhotos[savedId])
            assertTrue(captured.sessions.single().hasPhoto)
            assertEquals(savedId, captured.records.single().sessionId)
            val actual = File(photoPath)
            assertEquals(File(files, "session_photos/session_${savedId}.jpg").canonicalFile, actual.canonicalFile)
            val photoBytes = actual.readBytes()
            assertTrue(photoBytes.isNotEmpty())
            requireNotNull(BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes.size)).let { decoded ->
                try {
                    assertEquals(bitmap.width, decoded.width)
                    assertEquals(bitmap.height, decoded.height)
                } finally { decoded.recycle() }
            }
            val archive = RoomPortableInventoryExport(db, files, stage).prepare(passphrase).use {
                assertEquals(1, it.photos)
                ByteArrayOutputStream().also { output -> it.copyTo(output) }.toByteArray()
            }
            PortableInventoryImport.prepareInPrivateRoot(stage, ByteArrayInputStream(archive), passphrase).use {
                assertEquals(savedId, it.snapshot.photos.single().sessionId)
                it.openPhoto(savedId, {}).use { restored -> assertArrayEquals(photoBytes, restored.readBytes()) }
            }
            assertTrue(db.inventoryDao().getPendingSyncSessions().isEmpty())
            android.util.Log.i("ShelfPulseSyncQA", "portable_pending_photo_capture_fence_verified")
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) {
                // On early assertion failure, never close Room or delete
                // the synthetic root while an admitted noncancellable save
                // still owns it. Leave isolated leftovers in the disposable
                // emulator rather than race an unfinished writer.
                withTimeoutOrNull(10_000) { catalogHold.join() }
                withTimeoutOrNull(10_000) { captureJob?.join() }
                val saveDrained = !admitted || withTimeoutOrNull(12_000) {
                    while (vm?.savingDrafts?.value?.isNotEmpty() == true) delay(25)
                    true
                } == true
                passphrase.fill('\u0000')
                if (saveDrained && catalogHold.isCompleted && captureJob?.isCompleted != false) {
                    bitmap.recycle()
                    db.close()
                    check(root.deleteRecursively())
                } else error("Synthetic confirmed save did not drain")
            }
        }
    }

    /** Invoke the actual helper wired into Application startup with real Room
     * references. This is not a claim of an actual production process restart. */
    private suspend fun verifyRestoreOrphanReconciliation(
        db: ShelfPulseDatabase, files: File, referenced: File, expectedPhoto: ByteArray
    ) {
        val photoRoot = File(files, RestoredInventoryPhotoFolder.ROOT_NAME)
        val operation = requireNotNull(referenced.parentFile)
        val bytes = byteArrayOf(9, 6, 7)
        val orphan = File(operation, "session_999997.jpg").apply { check(!exists()); writeBytes(bytes) }
        val unknown = File(operation, "fixture-unknown.txt").apply { check(!exists()); writeBytes(bytes) }
        val impossibleId = File(operation, "session_9223372036854775808.jpg").apply { writeBytes(bytes) }
        val onlyOrphanDir = File(photoRoot, "restore-${UUID.randomUUID()}").apply { check(mkdir()) }
        val onlyOrphan = File(onlyOrphanDir, "session_999998.jpg").apply { writeBytes(bytes) }
        val unknownDir = File(photoRoot, "fixture-foreign").apply { check(mkdir()) }
        val unknownPhoto = File(unknownDir, "session_999999.jpg").apply { writeBytes(bytes) }
        val normal = File(files, "session_photos/session_999999.jpg").apply {
            check(parentFile!!.mkdir())
            writeBytes(bytes)
        }
        val link = File(operation, "session_999999.jpg").toPath()
        Files.createSymbolicLink(link, normal.toPath())
        assertEquals(1L, db.portableInventoryDao().countPhotoReferences(referenced.absolutePath))
        assertEquals(0L, db.portableInventoryDao().countPhotoReferences(orphan.absolutePath))
        RoomPortableInventoryRestore(db, files).reconcileUnreferencedPhotos()
        assertFalse(orphan.exists())
        assertFalse(onlyOrphan.exists())
        assertFalse(onlyOrphanDir.exists())
        assertArrayEquals(expectedPhoto, referenced.readBytes())
        assertArrayEquals(bytes, unknown.readBytes())
        assertArrayEquals(bytes, impossibleId.readBytes())
        assertArrayEquals(bytes, unknownPhoto.readBytes())
        assertArrayEquals(bytes, normal.readBytes())
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(normal.toPath(), Files.readSymbolicLink(link))
        assertEquals(1L, db.portableInventoryDao().countPhotoReferences(referenced.absolutePath))
        assertEquals(2L, db.portableInventoryDao().countRestoreSessions())
        android.util.Log.i("ShelfPulseSyncQA", "portable_startup_orphan_helper_verified")
    }

}
