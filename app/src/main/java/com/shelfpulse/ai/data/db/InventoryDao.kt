package com.shelfpulse.ai.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface InventoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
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

    @Query("SELECT * FROM shelf_scan_records WHERE sessionId = :sessionId")
    suspend fun getRecordsForSession(sessionId: Long): List<ShelfScanRecordEntity>

    @Query("DELETE FROM inventory_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    @Query("UPDATE inventory_sessions SET syncStatus = 'QUEUED', syncConnectionId = :connectionId, syncRecipientLabel = :recipientLabel, syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE id = :sessionId AND syncStatus = :reviewedStatus AND syncConnectionId IS :reviewedConnectionId AND syncRevision = :reviewedRevision AND syncStatus IN ('LOCAL_ONLY','HELD','FAILED','UNCERTAIN')")
    suspend fun queueForSync(sessionId: Long, connectionId: String, recipientLabel: String, reviewedStatus: String, reviewedConnectionId: String?, reviewedRevision: Long): Int

    @Query("UPDATE inventory_sessions SET syncStatus = 'SENDING', syncRecipientLabel = :recipientLabel, syncRevision = syncRevision + 1 WHERE id = :sessionId AND syncConnectionId = :connectionId AND syncStatus = 'QUEUED' AND syncRevision = :revision")
    suspend fun claimQueuedSync(sessionId: Long, connectionId: String, recipientLabel: String, revision: Long): Int

    @Query("UPDATE inventory_sessions SET syncStatus = 'UNCERTAIN', syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE syncStatus = 'SENDING'")
    suspend fun holdInterruptedSends(): Int

    @Query("UPDATE inventory_sessions SET syncStatus = :status, syncRevision = syncRevision + 1, lastSyncedAt = :syncedAt WHERE id = :sessionId AND syncConnectionId IS :connectionId AND syncRevision = :revision AND ((:status = 'HELD' AND syncStatus IN ('QUEUED','FAILED','SENDING')) OR (:status IN ('SYNCED','UNCERTAIN') AND syncStatus = 'SENDING'))")
    suspend fun finishBoundSync(sessionId: Long, connectionId: String?, revision: Long, status: String, syncedAt: Long?): Int

    @Query("UPDATE inventory_sessions SET syncStatus = 'HELD', syncRevision = syncRevision + 1, lastSyncedAt = NULL WHERE syncStatus IN ('QUEUED','FAILED') AND syncConnectionId = :retiredConnectionId")
    suspend fun holdRetiredConnectionRows(retiredConnectionId: String): Int

    @Query("UPDATE inventory_sessions SET photoPath = :photoPath WHERE id = :sessionId")
    suspend fun updatePhotoPath(sessionId: Long, photoPath: String)

    @Query("SELECT * FROM inventory_sessions WHERE syncStatus = 'QUEUED' ORDER BY timestamp ASC")
    suspend fun getPendingSyncSessions(): List<InventorySessionEntity>
}
