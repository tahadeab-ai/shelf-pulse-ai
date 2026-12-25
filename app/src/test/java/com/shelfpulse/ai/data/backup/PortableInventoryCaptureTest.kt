package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.PortableCaptureSessionRow
import org.junit.Assert.*
import org.junit.Test

class PortableInventoryCaptureTest {
    @Test fun rowAndAggregateLimitsAreCheckedBeforeLoading() {
        PortableCaptureLimits.validateCounts(10, 100, 20)
        assertThrows(IllegalArgumentException::class.java) {
            PortableCaptureLimits.validateCounts(0, 500_000, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortableCaptureLimits.validateCounts(10_001, 0, 0)
        }
        val max = PortableInventoryMetadataCodec.MAX_METADATA_BYTES.toLong()
        PortableCaptureLimits.validateBytes(max - 24, 0, 0, 0)
        assertThrows(IllegalArgumentException::class.java) {
            PortableCaptureLimits.validateBytes(max - 24, 1, 0, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortableCaptureLimits.validateBytes(0, Long.MAX_VALUE, 0, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortableCaptureLimits.validateBytes(0, 0, 0, PortableCaptureLimits.MAX_PATH_BYTES + 1)
        }
    }

    @Test fun projectionKeepsArabicAndDeliveryRiskWithoutLocalPathInSnapshot() {
        val row = PortableCaptureSessionRow(
            id = 12, timestamp = 42, shelfLocation = "رف", totalCount = 3,
            operatorNotes = "جرد تجريبي", mode = "SNAP", rawBoxCount = 4,
            mergedBoxCount = 3, tileCount = 1, durationMs = 7, barcode = "1234",
            productName = "ماء", expectedStock = 5, unitPrice = 3.5, depthMultiplier = 1,
            photoPath = "/private/fixture.jpg", priorDeliveryPossible = true
        )
        val session = RoomPortableInventoryCapture.portableSession(row)
        assertTrue(session.hasPhoto)
        assertTrue(session.priorDeliveryPossible)
        assertEquals("جرد تجريبي", session.operatorNotes)
        val captured = CapturedInventoryRows(listOf(session), emptyList(), emptyList(), mapOf(12L to row.photoPath!!))
        assertThrows(IllegalArgumentException::class.java) { captured.snapshot(emptyList()) }
        val snapshot = captured.snapshot(listOf(PortablePhoto(12, 7, "a".repeat(64))))
        val metadata = PortableInventoryMetadataCodec.encode(snapshot)
        assertFalse(String(metadata, Charsets.UTF_8).contains(row.photoPath!!))
        assertEquals("رف", snapshot.sessions.single().shelfLocation)
        assertEquals("UNCERTAIN", session.freshRestoreInsert().syncStatus)
        val held = RoomPortableInventoryCapture.portableSession(row.copy(photoPath = null, priorDeliveryPossible = false))
        assertFalse(held.hasPhoto)
        assertEquals("HELD", held.freshRestoreInsert().syncStatus)
    }

    @Test fun capacityDiagnosticsContainOnlyBoundedScalarFacts() {
        val sessions = assertThrows(BackupCapacityException::class.java) {
            PortableCaptureLimits.validateCounts(10_001, 0, 0)
        }.limit
        assertEquals(BackupCapacityLimit(BackupCapacityKind.SESSIONS, 10_001, 10_000), sessions)
        val metadata = assertThrows(BackupCapacityException::class.java) {
            PortableCaptureLimits.validateBytes(0, Long.MAX_VALUE, 0, 0)
        }.limit
        assertEquals(BackupCapacityLimit(BackupCapacityKind.METADATA_BYTES, Long.MAX_VALUE,
            PortableInventoryMetadataCodec.MAX_METADATA_BYTES.toLong()), metadata)
        val storage = assertThrows(BackupCapacityException::class.java) {
            PrivateEncryptedInventoryExport.requirePrivateStorage(100L, 0L)
        }.limit
        assertEquals(BackupCapacityLimit(BackupCapacityKind.PRIVATE_STORAGE_BYTES,
            100L + 32 * 1024 * 1024, 0L), storage)
        PrivateEncryptedInventoryExport.requirePrivateStorage(100L, storage.measured)
    }
}
