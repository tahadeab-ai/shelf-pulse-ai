package com.shelfpulse.ai.data.repository

import androidx.room.withTransaction
import com.shelfpulse.ai.data.backup.readBoundedRestorePhotoReferences
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.storage.OwnedSessionPhotoFiles
import java.io.File
import android.content.Context
import android.graphics.Bitmap
import com.shelfpulse.ai.data.storage.SessionPhotoStore
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE

import com.shelfpulse.ai.data.db.SessionDeletionOutcome
import com.shelfpulse.ai.data.db.InventoryDao
import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.InventorySessionWithUncertainty
import com.shelfpulse.ai.data.db.UNKNOWN_SYNC_CONNECTION
import com.shelfpulse.ai.domain.model.UncertainSyncRecipient
import com.shelfpulse.ai.data.db.ProductCatalogDao
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal class ManualEvidenceCommitUncertainException : IllegalStateException("Manual evidence commit could not be confirmed")

class InventoryRepository(
    private val dao: InventoryDao,
    private val catalogDao: ProductCatalogDao? = null,
    private val photoCleanupDatabase: ShelfPulseDatabase? = null,
    private val privateFilesDir: File? = null
) {

    private fun InventorySessionEntity.toDomain(uncertainty: List<UncertainSyncRecipient> = emptyList(),
        settlementCount: Long = 0, lastSettlementAt: Long? = null) =
        InventorySession(
            id = id, timestamp = timestamp, shelfLocation = shelfLocation, totalCount = totalCount,
            operatorNotes = operatorNotes, mode = mode, rawBoxCount = rawBoxCount, mergedBoxCount = mergedBoxCount,
            tileCount = tileCount, durationMs = durationMs, barcode = barcode, productName = productName,
            expectedStock = expectedStock, unitPrice = unitPrice, syncStatus = syncStatus, lastSyncedAt = lastSyncedAt,
            photoPath = photoPath, depthMultiplier = depthMultiplier, syncConnectionId = syncConnectionId,
            syncRevision = syncRevision, syncRecipientLabel = syncRecipientLabel, syncUncertainRecipients = uncertainty,
            syncSettlementCount = settlementCount, lastSyncSettlementAt = lastSettlementAt
        )

    private fun InventorySessionWithUncertainty.toDomain() = session.toDomain(
        uncertainRecipients.sortedBy { it.connectionKey }.map {
            UncertainSyncRecipient(it.connectionKey.takeUnless { key -> key == UNKNOWN_SYNC_CONNECTION }, it.recipientLabel)
        }, settlementCount, lastSettlementAt
    )

    val allSessions: Flow<List<InventorySession>> = dao.getAllSessionsWithUncertainty().map { rows ->
        rows.map { it.toDomain() }
    }

    suspend fun saveSession(session: InventorySession, records: List<ShelfScanRecord>): Long {
        val sessionEntity = InventorySessionEntity(
            id = session.id,
            timestamp = session.timestamp,
            shelfLocation = session.shelfLocation,
            totalCount = session.totalCount,
            operatorNotes = session.operatorNotes,
            mode = session.mode,
            rawBoxCount = session.rawBoxCount,
            mergedBoxCount = session.mergedBoxCount,
            tileCount = session.tileCount,
            durationMs = session.durationMs,
            barcode = session.barcode,
            productName = session.productName,
            expectedStock = session.expectedStock,
            unitPrice = session.unitPrice,
            syncStatus = if (session.syncStatus == "QUEUED" && session.syncConnectionId.isNullOrBlank()) "HELD" else session.syncStatus,
            lastSyncedAt = session.lastSyncedAt,
            photoPath = session.photoPath,
            depthMultiplier = session.depthMultiplier,
            syncConnectionId = session.syncConnectionId,
            syncRevision = session.syncRevision,
            syncRecipientLabel = session.syncRecipientLabel
        )

        val recordEntities = records.map { r ->
            ShelfScanRecordEntity(
                id = r.id,
                sessionId = session.id,
                x1 = r.x1,
                y1 = r.y1,
                x2 = r.x2,
                y2 = r.y2,
                confidence = r.confidence,
                classId = r.classId,
                trackId = r.trackId,
                isManual = r.isManual,
                skuId = r.skuId,
                embeddingBlob = r.embeddingBlob
            )
        }

        return dao.saveFullSession(sessionEntity, recordEntities)
    }

    /** Caller holds processInventorySnapshotFence. Required evidence is staged
     * before rows are inserted; promoted bytes are linked within the same Room
     * transaction as session/records. DB rollback leaves no visible count.
     */
    internal suspend fun saveManualSessionWithPhoto(
        session: InventorySession, records: List<ShelfScanRecord>, context: Context, bitmap: Bitmap
    ): Long {
        require(session.id == 0L && session.mode == MANUAL_SNAP_MODE && session.photoPath == null &&
            session.syncStatus == "LOCAL_ONLY" && records.all { it.isManual })
        val database = requireNotNull(photoCleanupDatabase)
        val root = requireNotNull(privateFilesDir)
        check(root.canonicalFile == context.filesDir.canonicalFile)
        val staged = SessionPhotoStore.stageManualPhoto(context, bitmap)
        var promoted: File? = null
        var promotedId: Long? = null
        var committed = false
        try {
            val id = database.withTransaction {
                val newId = saveSession(session, records)
                val photo = SessionPhotoStore.promoteManualPhoto(staged, newId)
                promoted = photo
                promotedId = newId
                SessionPhotoStore.syncManualPhotoDirectory(photo)
                dao.updatePhotoPath(newId, photo.absolutePath)
                check(dao.getSessionById(newId)?.photoPath == photo.absolutePath)
                newId
            }
            committed = true
            return id
        } catch (failure: Exception) {
            val photo = promoted
            val id = promotedId
            // A transport/transaction-ending error is not evidence of rollback.
            // Confirm the exact row before either reporting success or allowing
            // the operator to retry. Never automatically insert a second row.
            if (photo != null && id != null) {
                val row = try { dao.getSessionById(id) }
                    catch (_: Exception) { throw ManualEvidenceCommitUncertainException() }
                if (row?.photoPath == photo.absolutePath) {
                    committed = true
                    return id
                }
                if (row != null) throw ManualEvidenceCommitUncertainException()
            }
            throw failure
        } finally {
            if (!committed) {
                staged.delete()
                // If the DB outcome is uncertain, retain bytes until reference
                // reconciliation. Never remove a referenced or foreign file.
                promoted?.let { photo ->
                    try {
                        database.withTransaction {
                            OwnedSessionPhotoFiles.removeIfUnreferenced(root, photo.absolutePath, promotedId) {
                                database.portableInventoryDao().countPhotoReferences(it) > 0
                            }
                        }
                    } catch (_: Exception) {
                        android.util.Log.w("InventoryReview", "Manual evidence cleanup incomplete")
                    }
                }
            }
        }
    }

    suspend fun getRecordsForSession(sessionId: Long): List<ShelfScanRecord> {
        return dao.getRecordsForSession(sessionId).map { e ->
            ShelfScanRecord(
                id = e.id,
                sessionId = e.sessionId,
                x1 = e.x1,
                y1 = e.y1,
                x2 = e.x2,
                y2 = e.y2,
                confidence = e.confidence,
                classId = e.classId,
                trackId = e.trackId,
                isManual = e.isManual,
                skuId = e.skuId,
                embeddingBlob = e.embeddingBlob
            )
        }
    }

    suspend fun getSessionById(sessionId: Long): InventorySession? =
        dao.getSessionWithUncertainty(sessionId)?.toDomain()

    suspend fun deleteSession(sessionId: Long): SessionDeletionOutcome =
        processInventorySnapshotFence.withStableInventory {
            // Commit the row (and its cascade) first. If the process stops or
            // cleanup fails afterward, an orphan is safe; a linked missing
            // photo would instead make every subsequent backup fail.
            val result = dao.deleteSessionReturningPhotoPath(sessionId)
            if (result.outcome != SessionDeletionOutcome.DELETED) return@withStableInventory result.outcome
            val path = result.photoPath ?: return@withStableInventory result.outcome
            val database = photoCleanupDatabase ?: return@withStableInventory result.outcome
            val root = privateFilesDir ?: return@withStableInventory result.outcome
            try {
                database.withTransaction {
                    OwnedSessionPhotoFiles.removeIfUnreferenced(root, path, sessionId) {
                        database.portableInventoryDao().countPhotoReferences(it) > 0
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // This is post-commit cleanup, not a failed deletion. Retain
                // uncertain files for startup reconciliation; never retry the
                // destructive row operation based on a cleanup failure.
                android.util.Log.w("ShelfPulseBackup", "Deleted session photo cleanup incomplete")
            }
            result.outcome
        }

    /** Reclaim only regular, owned normal-capture photos proven unreferenced. */
    internal suspend fun reconcileUnreferencedSessionPhotos() {
        val database = photoCleanupDatabase ?: return
        val root = privateFilesDir ?: return
        processInventorySnapshotFence.withStableInventory {
            database.withTransaction {
                val referenceDao = database.portableInventoryDao()
                val references = readBoundedRestorePhotoReferences(
                    referenceDao::photoReferenceBudget, referenceDao::photoReferencePaths
                )
                OwnedSessionPhotoFiles.reconcileNormal(root, { dao.getSessionById(it) != null }) { it in references }
            }
        }
    }

    internal suspend fun settleRecipient(reviewed: InventorySession, recipient: UncertainSyncRecipient,
        confirmed: Boolean, unknownConfirmed: Boolean): Boolean {
        if (recipient !in reviewed.syncUncertainRecipients) return false
        return dao.settleReviewedRecipient(reviewed.id, reviewed.syncRevision, reviewed.syncStatus,
            reviewed.syncConnectionId, recipient.connectionId ?: UNKNOWN_SYNC_CONNECTION,
            recipient.recipientLabel, confirmed, unknownConfirmed, System.currentTimeMillis())
    }

    internal suspend fun queueForSync(reviewed: InventorySession, binding: com.shelfpulse.ai.data.sync.SyncBinding): Boolean {
        return dao.queueForSync(reviewed.id, binding.connectionId, binding.recipientLabel,
            reviewed.syncStatus, reviewed.syncConnectionId, reviewed.syncRevision) == 1
    }

    internal suspend fun finishBoundSync(sessionId: Long, connectionId: String?, revision: Long, status: String, syncedAt: Long? = null): Boolean {
        require(status in setOf("SYNCED", "UNCERTAIN", "HELD", "QUEUED"))
        return dao.finishBoundSync(sessionId, connectionId, revision, status, syncedAt) == 1
    }

    internal suspend fun claimQueuedSync(sessionId: Long, binding: com.shelfpulse.ai.data.sync.SyncBinding, revision: Long) =
        dao.claimQueuedSync(sessionId, binding.connectionId, binding.recipientLabel, revision) == 1

    internal suspend fun holdInterruptedSends() = dao.holdInterruptedSends()

    internal suspend fun holdRetiredConnectionRows(retiredConnectionId: String) = dao.holdRetiredConnectionRows(retiredConnectionId)

    internal suspend fun reconcileRetiredQueuedRows(prefs: com.shelfpulse.ai.data.sync.SyncPreferences): Boolean =
        com.shelfpulse.ai.data.sync.reconcileRetiredQueuedConnections(
            dao::getQueuedConnectionIds, prefs::readQueueRetirementProof, dao::holdRetiredQueuedConnection
        )

    suspend fun updatePhotoPath(sessionId: Long, photoPath: String) {
        dao.updatePhotoPath(sessionId, photoPath)
    }

    suspend fun getPendingSyncSessions(): List<InventorySession> =
        dao.getPendingSyncSessions().map { it.toDomain() }

    suspend fun upsertProduct(product: ProductCatalogEntity) {
        upsertProductFromReview(product, processCatalogWriteFence.confirm(product.updatedAt))
    }

    internal suspend fun upsertProductFromReview(product: ProductCatalogEntity, confirmation: CatalogConfirmation): Boolean {
        val catalog = catalogDao ?: return false
        return processCatalogWriteFence.commit(product.barcode, confirmation) {
            catalog.upsertProduct(product.copy(updatedAt = confirmation.wallTimeMs))
        }
    }

    suspend fun getProductByBarcode(barcode: String): ProductCatalogEntity? {
        return catalogDao?.getByBarcode(barcode)
    }

    suspend fun searchProducts(query: String): List<ProductCatalogEntity> {
        return catalogDao?.searchByName(query) ?: emptyList()
    }

    fun getAllProductsFlow(): Flow<List<ProductCatalogEntity>> {
        return catalogDao?.getAllFlow() ?: flowOf(emptyList())
    }

    suspend fun deleteProduct(barcode: String) {
        val catalog = catalogDao ?: return
        processCatalogWriteFence.commit(barcode, processCatalogWriteFence.confirm()) { catalog.delete(barcode) }
    }
}
