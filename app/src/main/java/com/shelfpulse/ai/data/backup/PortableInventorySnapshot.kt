package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.InventorySessionWithUncertainty
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.data.db.SyncUncertainRecipientEntity
import com.shelfpulse.ai.data.db.UNKNOWN_SYNC_CONNECTION
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE

/**
 * Versioned inventory-only logical snapshot. No endpoint, token, connection ID,
 * recipient label, absolute path, preferences, SQLite file or worker state is
 * part of this contract. An external archive codec must authenticate and bound
 * its input before constructing this graph.
 */
internal data class PortableInventorySnapshot(
    val version: Int,
    val sessions: List<PortableSession>,
    val records: List<ShelfScanRecordEntity>,
    val catalog: List<ProductCatalogEntity>,
    val photos: List<PortablePhoto>
) {
    fun validate() {
        require(isSupportedVersion(version)) { "Unsupported backup version" }
        require(sessions.size <= MAX_SESSIONS && records.size <= MAX_RECORDS &&
            catalog.size <= MAX_CATALOG && photos.size <= MAX_SESSIONS) { "Backup exceeds inventory limits" }
        // v1 may contain a valid experimental manual row; accept it only for
        // migration. v2 is canonical only when manual provenance is present.
        require(version != MANUAL_VERSION || canonicalVersion(sessions) == MANUAL_VERSION) {
            "Manual backup version requires a manual inventory session"
        }
        val ids = sessions.map { it.id }.toHashSet()
        require(ids.size == sessions.size && ids.all { it > 0 }) { "Invalid session IDs" }
        require(records.map { it.id }.toHashSet().size == records.size &&
            records.all { it.id > 0 && it.sessionId in ids }) { "Invalid record linkage" }
        require(catalog.map { it.barcode }.toHashSet().size == catalog.size) { "Duplicate catalog barcode" }
        for (session in sessions) session.validate()
        for (item in catalog) {
            require(item.barcode.isNotBlank() && item.barcode.length <= MAX_TEXT &&
                item.name.length <= MAX_TEXT && item.brand.length <= MAX_TEXT &&
                item.expectedStock >= 0 && item.unitPrice.isFinite() &&
                item.unitPrice >= 0 && item.updatedAt >= 0L) { "Invalid catalog entry" }
        }
        for (record in records) {
            require(listOf(record.x1, record.y1, record.x2, record.y2, record.confidence).all { it.isFinite() } &&
                (record.skuId?.length ?: 0) <= MAX_TEXT &&
                (record.embeddingBlob?.size ?: 0) <= MAX_EMBEDDING_BYTES) { "Invalid scan record" }
        }
        val photoIds = photos.map { it.sessionId }.toHashSet()
        require(photoIds.size == photos.size && photoIds.all { it in ids }) { "Invalid photo linkage" }
        require(photoIds == sessions.filter { it.hasPhoto }.map { it.id }.toHashSet()) { "Missing or unexpected photo" }
        var photoBytes = 0L
        for (photo in photos) {
            require(photo.byteCount in 1..MAX_PHOTO_BYTES && SHA256.matches(photo.sha256)) { "Invalid photo descriptor" }
            photoBytes += photo.byteCount
            require(photoBytes <= MAX_TOTAL_PHOTO_BYTES) { "Backup exceeds photo size limit" }
        }
    }

    companion object {
        // Keep the old metadata bytes and reader compatibility for inventories
        // with no manual Snap sessions. The encryption envelope is independent.
        const val VERSION = 1
        const val MANUAL_VERSION = 2

        fun isSupportedVersion(version: Int): Boolean = version == VERSION || version == MANUAL_VERSION

        fun canonicalVersion(sessions: List<PortableSession>): Int =
            if (sessions.any { it.mode == MANUAL_SNAP_MODE }) MANUAL_VERSION else VERSION
        const val MAX_SESSIONS = 10_000
        const val MAX_RECORDS = 500_000
        const val MAX_CATALOG = 100_000
        const val MAX_TEXT = 16_384
        const val MAX_EMBEDDING_BYTES = 64 * 1024
        const val MAX_PHOTO_BYTES = 16L * 1024 * 1024
        const val MAX_TOTAL_PHOTO_BYTES = 2L * 1024 * 1024 * 1024
        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}

internal data class PortablePhoto(
    val sessionId: Long,
    val byteCount: Long,
    val sha256: String
) {
    // The codec must accept only this computed entry name. Never open an
    // archive-supplied absolute path or map untrusted names to local storage.
    val entryName: String get() = "photos/session_${sessionId}.jpg"
}

internal data class PortableSession(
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
    val hasPhoto: Boolean,
    // Preserve the fact that a previous recipient could have received the
    // inventory, but never export its configuration or resume its request.
    val priorDeliveryPossible: Boolean
) {
    fun validate() {
        require(id > 0 && timestamp >= 0L && totalCount >= 0 && rawBoxCount >= 0 &&
            mergedBoxCount >= 0 && tileCount >= 0 && durationMs >= 0L &&
            depthMultiplier in 1..20 && (expectedStock == null || expectedStock >= 0) &&
            (unitPrice == null || (unitPrice.isFinite() && unitPrice >= 0)) &&
            listOfNotNull(shelfLocation, operatorNotes, mode, barcode, productName)
                .all { it.length <= PortableInventorySnapshot.MAX_TEXT }) { "Invalid inventory session" }
    }

    /** Fresh destination insert. The archive ID is only a relationship key,
     * never a destination identity. The restore transaction attaches any
     * verified photo after Room allocates the new local session ID. */
    fun freshRestoreInsert(): InventorySessionEntity {
        validate()
        return InventorySessionEntity(
            id = 0, timestamp = timestamp, shelfLocation = shelfLocation, totalCount = totalCount,
            operatorNotes = operatorNotes, mode = mode, rawBoxCount = rawBoxCount,
            mergedBoxCount = mergedBoxCount, tileCount = tileCount, durationMs = durationMs,
            barcode = barcode, productName = productName, expectedStock = expectedStock,
            unitPrice = unitPrice, depthMultiplier = depthMultiplier, photoPath = null,
            syncStatus = if (priorDeliveryPossible) "UNCERTAIN" else "HELD",
            lastSyncedAt = null, syncConnectionId = null, syncRevision = 0,
            syncRecipientLabel = null
        )
    }

    fun restoredUncertainty(localSessionId: Long): SyncUncertainRecipientEntity? {
        require(localSessionId > 0) { "Invalid local restore identity" }
        return if (priorDeliveryPossible) SyncUncertainRecipientEntity(localSessionId, UNKNOWN_SYNC_CONNECTION, null) else null
    }

    companion object {
        fun capture(row: InventorySessionWithUncertainty): PortableSession {
            val session = row.session
            return PortableSession(
                session.id, session.timestamp, session.shelfLocation, session.totalCount,
                session.operatorNotes, session.mode, session.rawBoxCount, session.mergedBoxCount,
                session.tileCount, session.durationMs, session.barcode, session.productName,
                session.expectedStock, session.unitPrice, session.depthMultiplier,
                !session.photoPath.isNullOrBlank(),
                row.uncertainRecipients.isNotEmpty() || row.settlementCount > 0 || session.syncStatus !in setOf("LOCAL_ONLY", "HELD") ||
                    session.lastSyncedAt != null
            ).also { it.validate() }
        }
    }
}

/** Preserve authenticated record contents while allocating fresh local row identity. */
internal fun ShelfScanRecordEntity.freshRestoreInsert(localSessionId: Long): ShelfScanRecordEntity {
    require(localSessionId > 0) { "Invalid local restore identity" }
    return copy(id = 0, sessionId = localSessionId)
}
