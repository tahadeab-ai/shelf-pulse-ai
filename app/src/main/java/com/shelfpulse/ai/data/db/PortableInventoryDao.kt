package com.shelfpulse.ai.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Dedicated portable inventory boundary. Restore never uses normal upsert APIs. */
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

    @Query("SELECT COUNT(*) FROM sync_recipient_settlements")
    suspend fun countRestoreSettlements(): Long

    // Preflight the exact positional archive budget without materializing
    // any text/blob rows or recipient details. SQLite stores UTF-8 in this DB.
    @Query("""
        SELECT COALESCE(SUM(
            62 + length(CAST(shelfLocation AS BLOB)) +
            length(CAST(operatorNotes AS BLOB)) + length(CAST(mode AS BLOB)) +
            CASE WHEN barcode IS NULL THEN 0 ELSE 4 + length(CAST(barcode AS BLOB)) END +
            CASE WHEN productName IS NULL THEN 0 ELSE 4 + length(CAST(productName AS BLOB)) END +
            CASE WHEN expectedStock IS NULL THEN 0 ELSE 4 END +
            CASE WHEN unitPrice IS NULL THEN 0 ELSE 8 END +
            CASE WHEN photoPath IS NULL THEN 0 ELSE 84 END
        ), 0) FROM inventory_sessions
    """)
    suspend fun sessionMetadataBytes(): Long

    @Query("""
        SELECT COALESCE(SUM(47 +
            CASE WHEN skuId IS NULL THEN 0 ELSE 4 + length(CAST(skuId AS BLOB)) END +
            CASE WHEN embeddingBlob IS NULL THEN 0 ELSE 4 + length(embeddingBlob) END
        ), 0) FROM shelf_scan_records
    """)
    suspend fun recordMetadataBytes(): Long

    @Query("""
        SELECT COALESCE(SUM(32 + length(CAST(barcode AS BLOB)) +
            length(CAST(name AS BLOB)) + length(CAST(brand AS BLOB))), 0)
        FROM product_catalog
    """)
    suspend fun catalogMetadataBytes(): Long

    @Query("""
        SELECT COUNT(*) FROM inventory_sessions WHERE
            length(CAST(shelfLocation AS BLOB)) > 65536 OR
            length(CAST(operatorNotes AS BLOB)) > 65536 OR
            length(CAST(mode AS BLOB)) > 65536 OR
            length(CAST(barcode AS BLOB)) > 65536 OR
            length(CAST(productName AS BLOB)) > 65536 OR
            length(CAST(photoPath AS BLOB)) > 4096
    """)
    suspend fun oversizedSessionFields(): Long

    @Query("""
        SELECT COUNT(*) FROM shelf_scan_records WHERE
            length(CAST(skuId AS BLOB)) > 65536 OR length(embeddingBlob) > 65536
    """)
    suspend fun oversizedRecordFields(): Long

    @Query("""
        SELECT COUNT(*) FROM product_catalog WHERE
            length(CAST(barcode AS BLOB)) > 65536 OR
            length(CAST(name AS BLOB)) > 65536 OR length(CAST(brand AS BLOB)) > 65536
    """)
    suspend fun oversizedCatalogFields(): Long

    @Query("SELECT COALESCE(SUM(length(CAST(photoPath AS BLOB))), 0) FROM inventory_sessions")
    suspend fun photoPathBytes(): Long

    // Export only data needed for the inventory. Compute a conservative
    // prior-delivery bit in SQL; do not materialize any recipient or binding.
    @Query("""
        SELECT id, timestamp, shelfLocation, totalCount, operatorNotes, mode,
            rawBoxCount, mergedBoxCount, tileCount, durationMs, barcode,
            productName, expectedStock, unitPrice, depthMultiplier, photoPath,
            CASE WHEN syncStatus NOT IN ('LOCAL_ONLY','HELD') OR lastSyncedAt IS NOT NULL OR
                EXISTS (SELECT 1 FROM sync_uncertain_recipients u WHERE u.sessionId = inventory_sessions.id) OR
                EXISTS (SELECT 1 FROM sync_recipient_settlements a WHERE a.sessionId = inventory_sessions.id)
            THEN 1 ELSE 0 END AS priorDeliveryPossible
        FROM inventory_sessions ORDER BY id
    """)
    suspend fun captureSessions(): List<PortableCaptureSessionRow>

    @Query("SELECT * FROM shelf_scan_records ORDER BY id")
    suspend fun captureRecords(): List<ShelfScanRecordEntity>

    @Query("SELECT * FROM product_catalog ORDER BY barcode")
    suspend fun captureCatalog(): List<ProductCatalogEntity>

    @Query("SELECT COUNT(*) FROM inventory_sessions WHERE photoPath = :path")
    suspend fun countPhotoReferences(path: String): Long

    // Cleanup is a single bounded snapshot, not one unindexed table scan
    // per filesystem entry. The caller validates this aggregate before
    // allocating any rows and reads the paths in the same Room transaction.
    @Query("""
        SELECT COUNT(*) AS rowCount,
            COALESCE(SUM(length(CAST(photoPath AS BLOB))), 0) AS totalBytes,
            COALESCE(MAX(length(CAST(photoPath AS BLOB))), 0) AS maxPathBytes
        FROM inventory_sessions WHERE photoPath IS NOT NULL
    """)
    suspend fun photoReferenceBudget(): PortablePhotoReferenceBudget

    @Query("SELECT photoPath FROM inventory_sessions WHERE photoPath IS NOT NULL LIMIT :limit")
    suspend fun photoReferencePaths(limit: Int): List<String>


    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreSession(session: InventorySessionEntity): Long

    @Query("UPDATE inventory_sessions SET photoPath = :path WHERE id = :localSessionId AND photoPath IS NULL")
    suspend fun attachRestorePhoto(localSessionId: Long, path: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreRecords(records: List<ShelfScanRecordEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreCatalog(products: List<ProductCatalogEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRestoreUncertainty(recipient: SyncUncertainRecipientEntity)
}

/** Only counts and byte lengths; no paths are materialized during preflight. */
data class PortablePhotoReferenceBudget(
    val rowCount: Long,
    val totalBytes: Long,
    val maxPathBytes: Long
)

/** Internal export projection. photoPath is for trusted private staging only. */
data class PortableCaptureSessionRow(
    val id: Long,
    val timestamp: Long,
    val shelfLocation: String,
    val totalCount: Int,
    val operatorNotes: String,
    val mode: String,
    val rawBoxCount: Int,
    val mergedBoxCount: Int,
    val tileCount: Int,
    val durationMs: Long,
    val barcode: String?,
    val productName: String?,
    val expectedStock: Int?,
    val unitPrice: Double?,
    val depthMultiplier: Int,
    val photoPath: String?,
    val priorDeliveryPossible: Boolean
)
