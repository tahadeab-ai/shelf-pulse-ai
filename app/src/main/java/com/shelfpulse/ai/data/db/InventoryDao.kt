package com.shelfpulse.ai.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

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
    @Query("SELECT * FROM inventory_sessions ORDER BY timestamp DESC")
    fun getAllSessionsWithUncertainty(): Flow<List<InventorySessionWithUncertainty>>

    @Transaction
    @Query("SELECT * FROM inventory_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionWithUncertainty(sessionId: Long): InventorySessionWithUncertainty?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUncertainRecipient(recipient: SyncUncertainRecipientEntity): Long

    @Query("SELECT * FROM shelf_scan_records WHERE sessionId = :sessionId")
    suspend fun getRecordsForSession(sessionId: Long): List<ShelfScanRecordEntity>

    @Query("DELETE FROM inventory_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    /** Return only the photo of the row actually deleted in this transaction. */
    @Transaction
    suspend fun deleteSessionReturningPhotoPath(sessionId: Long): String? {
        val row = getSessionById(sessionId) ?: return null
        deleteSession(sessionId)
        return row.photoPath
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

    @Query("UPDATE inventory_sessions SET photoPath = :photoPath WHERE id = :sessionId")
    suspend fun updatePhotoPath(sessionId: Long, photoPath: String)

    @Query("SELECT * FROM inventory_sessions WHERE syncStatus = 'QUEUED' ORDER BY timestamp ASC")
    suspend fun getPendingSyncSessions(): List<InventorySessionEntity>
}
