package com.shelfpulse.ai.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

enum class SessionDeletionOutcome { DELETED, PROTECTED, MISSING }

data class SessionDeletionResult(val outcome: SessionDeletionOutcome, val photoPath: String? = null)

@Dao
interface InventoryDao {

    // Existing IDs must not replace a session and cascade-delete its records and delivery history.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSession(session: InventorySessionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertScanRecords(records: List<ShelfScanRecordEntity>)

    @Transaction
    suspend fun saveFullSession(
        session: InventorySessionEntity,
        records: List<ShelfScanRecordEntity>
    ): Long {
        val sessionId = insertSession(session)
        val mappedRecords = records.map { it.copy(sessionId = sessionId) }
        insertScanRecords(mappedRecords)
        return sessionId
    }

    @Query("SELECT * FROM inventory_sessions ORDER BY timestamp DESC")
    fun getAllSessions(): Flow<List<InventorySessionEntity>>

    @Query("SELECT * FROM inventory_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: Long): InventorySessionEntity?

    @Transaction
    @Query("SELECT inventory_sessions.*, (SELECT COUNT(*) FROM sync_recipient_settlements WHERE sessionId = inventory_sessions.id) AS settlementCount, (SELECT MAX(settledAt) FROM sync_recipient_settlements WHERE sessionId = inventory_sessions.id) AS lastSettlementAt FROM inventory_sessions ORDER BY timestamp DESC")
    fun getAllSessionsWithUncertainty(): Flow<List<InventorySessionWithUncertainty>>

    @Transaction
    @Query("SELECT inventory_sessions.*, (SELECT COUNT(*) FROM sync_recipient_settlements WHERE sessionId = inventory_sessions.id) AS settlementCount, (SELECT MAX(settledAt) FROM sync_recipient_settlements WHERE sessionId = inventory_sessions.id) AS lastSettlementAt FROM inventory_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionWithUncertainty(sessionId: Long): InventorySessionWithUncertainty?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUncertainRecipient(recipient: SyncUncertainRecipientEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecipientSettlement(settlement: SyncRecipientSettlementEntity)

    @Query("DELETE FROM sync_uncertain_recipients WHERE sessionId = :sessionId AND connectionKey = :connectionKey AND recipientLabel IS :recipientLabel")
    suspend fun removeReviewedUncertainty(sessionId: Long, connectionKey: String, recipientLabel: String?): Int

    @Query("""
        UPDATE inventory_sessions SET
            syncStatus = CASE WHEN syncStatus IN ('UNCERTAIN','FAILED') AND
                (SELECT COUNT(*) FROM sync_uncertain_recipients WHERE sessionId = :sessionId) = 1
                THEN 'HELD' ELSE syncStatus END,
            lastSyncedAt = CASE WHEN syncStatus IN ('UNCERTAIN','FAILED') AND
                (SELECT COUNT(*) FROM sync_uncertain_recipients WHERE sessionId = :sessionId) = 1
                THEN NULL ELSE lastSyncedAt END,
            syncRevision = syncRevision + 1
        WHERE id = :sessionId AND syncRevision = :reviewedRevision AND syncRevision < 9223372036854775807
            AND syncStatus = :reviewedStatus AND syncConnectionId IS :reviewedConnectionId
            AND syncStatus IN ('LOCAL_ONLY','HELD','FAILED','UNCERTAIN','SYNCED')
            AND EXISTS (SELECT 1 FROM sync_uncertain_recipients WHERE sessionId = :sessionId
                AND connectionKey = :connectionKey AND recipientLabel IS :recipientLabel)
    """)
    suspend fun claimReviewedSettlement(sessionId: Long, reviewedRevision: Long, reviewedStatus: String,
        reviewedConnectionId: String?, connectionKey: String, recipientLabel: String?): Int

    /** Explicit local operator acknowledgement only; no network or queue admission. */
    @Transaction
    suspend fun settleReviewedRecipient(sessionId: Long, reviewedRevision: Long, reviewedStatus: String,
        reviewedConnectionId: String?, connectionKey: String, recipientLabel: String?,
        confirmed: Boolean, unknownConfirmed: Boolean, settledAt: Long): Boolean {
        if (!confirmed || (connectionKey == UNKNOWN_SYNC_CONNECTION && !unknownConfirmed) ||
            connectionKey.isBlank() || settledAt <= 0) return false
        if (claimReviewedSettlement(sessionId, reviewedRevision, reviewedStatus, reviewedConnectionId,
                connectionKey, recipientLabel) != 1) return false
        check(removeReviewedUncertainty(sessionId, connectionKey, recipientLabel) == 1)
        insertRecipientSettlement(SyncRecipientSettlementEntity(sessionId, connectionKey,
            reviewedRevision + 1, recipientLabel, reviewedStatus, settledAt))
        return true
    }

    @Query("SELECT * FROM shelf_scan_records WHERE sessionId = :sessionId")
    suspend fun getRecordsForSession(sessionId: Long): List<ShelfScanRecordEntity>

    @Query("DELETE FROM inventory_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    // Atomic with the worker's revision/status claim and unresolved-recipient insert.
    @Query("DELETE FROM inventory_sessions WHERE id = :sessionId AND syncStatus NOT IN ('SENDING','UNCERTAIN','FAILED') AND NOT EXISTS (SELECT 1 FROM sync_uncertain_recipients WHERE sessionId = :sessionId)")
    suspend fun deleteReconciledSession(sessionId: Long): Int

    /** Return only the photo of a row actually deleted, never a protected ledger. */
    @Transaction
    suspend fun deleteSessionReturningPhotoPath(sessionId: Long): SessionDeletionResult {
        val row = getSessionById(sessionId) ?: return SessionDeletionResult(SessionDeletionOutcome.MISSING)
        if (deleteReconciledSession(sessionId) != 1) return SessionDeletionResult(SessionDeletionOutcome.PROTECTED)
        return SessionDeletionResult(SessionDeletionOutcome.DELETED, row.photoPath)
    }

    @Query("UPDATE inventory_sessions SET syncStatus = 'QUEUED', syncConnectionId = :connectionId, syncRecipientLabel = :recipientLabel, syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE id = :sessionId AND syncStatus = :reviewedStatus AND syncConnectionId IS :reviewedConnectionId AND syncRevision = :reviewedRevision AND syncStatus IN ('LOCAL_ONLY','HELD','FAILED','UNCERTAIN')")
    suspend fun queueForSync(sessionId: Long, connectionId: String, recipientLabel: String, reviewedStatus: String, reviewedConnectionId: String?, reviewedRevision: Long): Int

    @Query("UPDATE inventory_sessions SET syncStatus = 'SENDING', syncRecipientLabel = :recipientLabel, syncRevision = syncRevision + 1 WHERE id = :sessionId AND syncConnectionId = :connectionId AND syncStatus = 'QUEUED' AND syncRevision = :revision")
    suspend fun claimQueuedSync(sessionId: Long, connectionId: String, recipientLabel: String, revision: Long): Int

    @Query("SELECT * FROM inventory_sessions WHERE syncStatus = 'SENDING'")
    suspend fun getInterruptedSends(): List<InventorySessionEntity>

    @Transaction
    suspend fun holdInterruptedSends(): Int {
        var held = 0
        for (row in getInterruptedSends()) {
            held += finishBoundSync(row.id, row.syncConnectionId, row.syncRevision, "UNCERTAIN", null)
        }
        return held
    }

    @Query("UPDATE inventory_sessions SET syncStatus = :status, syncRevision = syncRevision + 1, lastSyncedAt = :syncedAt WHERE id = :sessionId AND syncConnectionId IS :connectionId AND syncRevision = :revision AND ((:status = 'HELD' AND syncStatus IN ('QUEUED','FAILED','SENDING')) OR (:status IN ('SYNCED','UNCERTAIN','QUEUED') AND syncStatus = 'SENDING'))")
    suspend fun updateBoundSync(sessionId: Long, connectionId: String?, revision: Long, status: String, syncedAt: Long?): Int

    @Transaction
    suspend fun finishBoundSync(sessionId: Long, connectionId: String?, revision: Long, status: String, syncedAt: Long?): Int {
        val row = if (status == "UNCERTAIN") getSessionById(sessionId) else null
        val changed = updateBoundSync(sessionId, connectionId, revision, status, syncedAt)
        if (changed == 1 && status == "UNCERTAIN") {
            // The revision CAS and insertion are one transaction. Never remember
            // a receiver from a stale attempt or lose history if a process dies.
            val attempted = checkNotNull(row)
            insertUncertainRecipient(SyncUncertainRecipientEntity(
                sessionId,
                attempted.syncConnectionId ?: UNKNOWN_SYNC_CONNECTION,
                attempted.syncRecipientLabel
            ))
        }
        return changed
    }

    @Query("UPDATE inventory_sessions SET syncStatus = 'HELD', syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE syncStatus IN ('QUEUED','FAILED') AND syncConnectionId = :retiredConnectionId")
    suspend fun holdRetiredConnectionRows(retiredConnectionId: String): Int

    @Query("SELECT DISTINCT syncConnectionId FROM inventory_sessions WHERE syncStatus = 'QUEUED'")
    suspend fun getQueuedConnectionIds(): List<String?>

    // Never change SENDING/UNCERTAIN/FAILED or recipient/settlement history here.
    // A published connection ID is never reused after its retirement.
    @Query("UPDATE inventory_sessions SET syncStatus = 'HELD', syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE syncStatus = 'QUEUED' AND syncConnectionId IS :retiredConnectionId AND syncRevision < 9223372036854775807")
    suspend fun holdRetiredQueuedConnection(retiredConnectionId: String?): Int

    @Query("UPDATE inventory_sessions SET photoPath = :photoPath WHERE id = :sessionId")
    suspend fun updatePhotoPath(sessionId: Long, photoPath: String)

    @Query("SELECT * FROM inventory_sessions WHERE syncStatus = 'QUEUED' ORDER BY timestamp ASC")
    suspend fun getPendingSyncSessions(): List<InventorySessionEntity>
}
