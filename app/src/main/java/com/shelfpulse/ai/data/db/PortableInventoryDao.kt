package com.shelfpulse.ai.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Dedicated restore boundary: never use the normal REPLACE/upsert APIs. */
@Dao
interface PortableInventoryDao {
    @Query("SELECT COUNT(*) FROM inventory_sessions")
    suspend fun countRestoreSessions(): Long

    @Query("SELECT COUNT(*) FROM shelf_scan_records")
    suspend fun countRestoreRecords(): Long

    @Query("SELECT COUNT(*) FROM product_catalog")
    suspend fun countRestoreCatalog(): Long

    @Query("SELECT COUNT(*) FROM sync_uncertain_recipients")
    suspend fun countRestoreUncertainties(): Long

    @Query("SELECT COUNT(*) FROM inventory_sessions WHERE photoPath = :path")
    suspend fun countPhotoReferences(path: String): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreSession(session: InventorySessionEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreRecords(records: List<ShelfScanRecordEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreCatalog(products: List<ProductCatalogEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreUncertainty(recipient: SyncUncertainRecipientEntity)
}
