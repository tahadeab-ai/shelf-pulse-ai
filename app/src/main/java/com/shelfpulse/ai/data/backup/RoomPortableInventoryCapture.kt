package com.shelfpulse.ai.data.backup

import androidx.room.withTransaction
import com.shelfpulse.ai.data.db.PortableCaptureSessionRow
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.data.repository.processInventorySnapshotFence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Only nonsecret scalar budget facts may cross from export to the UI. */
internal enum class BackupCapacityKind {
    SESSIONS, RECORDS, CATALOG, METADATA_BYTES, PATH_BYTES, OVERSIZED_ROWS,
    PHOTO_BYTES, TOTAL_PHOTO_BYTES, PRIVATE_STORAGE_BYTES
}
internal data class BackupCapacityLimit(val kind: BackupCapacityKind, val measured: Long, val maximum: Long)
internal class BackupCapacityException(val limit: BackupCapacityLimit) :
    IllegalArgumentException("Inventory exceeds portable backup capacity")

internal fun requireBackupCapacity(kind: BackupCapacityKind, measured: Long, maximum: Long) {
    require(measured >= 0 && maximum >= 0) { "Invalid backup capacity measurement" }
    if (measured > maximum) throw BackupCapacityException(BackupCapacityLimit(kind, measured, maximum))
}

/** Preflight before loading any potentially large Room result set. */
internal object PortableCaptureLimits {
    const val MAX_PATH_BYTES = 4L * 1024 * 1024
    internal const val METADATA_HEADER_BYTES = 24L

    fun validateCounts(sessions: Long, records: Long, catalog: Long) {
        requireBackupCapacity(BackupCapacityKind.SESSIONS, sessions, PortableInventorySnapshot.MAX_SESSIONS.toLong())
        requireBackupCapacity(BackupCapacityKind.RECORDS, records, PortableInventorySnapshot.MAX_RECORDS.toLong())
        requireBackupCapacity(BackupCapacityKind.CATALOG, catalog, PortableInventorySnapshot.MAX_CATALOG.toLong())
        // Even zero-length fields consume positional framing bytes.
        validateBytes(sessions * 62, records * 47, catalog * 32, 0)
    }

    fun validateBytes(sessions: Long, records: Long, catalog: Long, paths: Long) {
        val max = PortableInventoryMetadataCodec.MAX_METADATA_BYTES.toLong()
        require(listOf(sessions, records, catalog, paths).all { it >= 0 }) { "Invalid backup metadata budget" }
        // Saturate an unexpected huge aggregate instead of allowing overflow.
        val total = listOf(sessions, records, catalog).fold(METADATA_HEADER_BYTES) { sum, size ->
            if (size > Long.MAX_VALUE - sum) Long.MAX_VALUE else sum + size
        }
        requireBackupCapacity(BackupCapacityKind.METADATA_BYTES, total, max)
        requireBackupCapacity(BackupCapacityKind.PATH_BYTES, paths, MAX_PATH_BYTES)
    }
}

/** No recipient configuration or worker data enters this capture object. */
internal class CapturedInventoryRows(
    val sessions: List<PortableSession>,
    val records: List<ShelfScanRecordEntity>,
    val catalog: List<ProductCatalogEntity>,
    // Local source paths remain in this internal handle, never the archive.
    val sourcePhotos: Map<Long, String>
) {
    fun snapshot(photos: List<PortablePhoto>): PortableInventorySnapshot =
        PortableInventorySnapshot(PortableInventorySnapshot.canonicalVersion(sessions), sessions, records, catalog, photos)
            .also { it.validate() }
}

/**
 * Consistent logical read of a bounded inventory graph. Photos are not read
 * here. Export must stage trusted files from the captured path set and refuse
 * missing/changed source bytes before writing an authenticated archive.
 * No backup settings, sync bindings, recipient labels, or raw DB copy.
 */
internal class RoomPortableInventoryCapture(private val database: ShelfPulseDatabase) {
    suspend fun captureRows(): CapturedInventoryRows = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        // Acquire before Room's transaction, never while holding a DAO or
        // filesystem lock. Release before export stages/encrypts photo bytes.
        processInventorySnapshotFence.withStableInventory {
            database.withTransaction {
                context.ensureActive()
                val dao = database.portableInventoryDao()
                val sessionCount = dao.countRestoreSessions()
                val recordCount = dao.countRestoreRecords()
                val catalogCount = dao.countRestoreCatalog()
                PortableCaptureLimits.validateCounts(sessionCount, recordCount, catalogCount)
                // Counts are bounded above; this sum counts affected rows,
                // not field contents or any paths.
                requireBackupCapacity(BackupCapacityKind.OVERSIZED_ROWS,
                    dao.oversizedSessionFields() + dao.oversizedRecordFields() + dao.oversizedCatalogFields(), 0)
                PortableCaptureLimits.validateBytes(
                    dao.sessionMetadataBytes(), dao.recordMetadataBytes(),
                    dao.catalogMetadataBytes(), dao.photoPathBytes()
                )
                context.ensureActive()
                val rows = dao.captureSessions()
                val records = dao.captureRecords()
                val catalog = dao.captureCatalog()
                check(rows.size.toLong() == sessionCount && records.size.toLong() == recordCount &&
                    catalog.size.toLong() == catalogCount) { "Inventory changed during backup capture" }
                val photos = linkedMapOf<Long, String>()
                val sessions = rows.map { row ->
                    context.ensureActive()
                    row.photoPath?.takeUnless { it.isBlank() }?.let { photos[row.id] = it }
                    portableSession(row)
                }
                context.ensureActive()
                CapturedInventoryRows(sessions, records, catalog, photos.toMap())
            }
        }
    }

    companion object {
        internal fun portableSession(row: PortableCaptureSessionRow): PortableSession =
            PortableSession(
                id = row.id, timestamp = row.timestamp, shelfLocation = row.shelfLocation,
                totalCount = row.totalCount, operatorNotes = row.operatorNotes, mode = row.mode,
                rawBoxCount = row.rawBoxCount, mergedBoxCount = row.mergedBoxCount,
                tileCount = row.tileCount, durationMs = row.durationMs, barcode = row.barcode,
                productName = row.productName, expectedStock = row.expectedStock, unitPrice = row.unitPrice,
                depthMultiplier = row.depthMultiplier, hasPhoto = !row.photoPath.isNullOrBlank(),
                priorDeliveryPossible = row.priorDeliveryPossible
            ).also { it.validate() }
    }
}
