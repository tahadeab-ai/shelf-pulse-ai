package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.InventorySessionEntity
import com.shelfpulse.ai.data.db.InventorySessionWithUncertainty
import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.data.db.SyncUncertainRecipientEntity
import com.shelfpulse.ai.data.db.UNKNOWN_SYNC_CONNECTION
import org.junit.Assert.*
import org.junit.Test

class PortableInventorySnapshotTest {
    private fun source(status: String = "LOCAL_ONLY", photo: Boolean = true) = InventorySessionEntity(
        id = 17, timestamp = 123, shelfLocation = "رف", totalCount = 12,
        operatorNotes = "fixture", mode = "SNAP_AND_VERIFY", depthMultiplier = 2,
        syncStatus = status, photoPath = if (photo) "/old/device/private/session_17.jpg" else null,
        syncConnectionId = "fixture-old-binding", syncRecipientLabel = "fixture-old-recipient",
        syncRevision = 4, lastSyncedAt = null
    )

    private fun snapshot(): PortableInventorySnapshot {
        val session = PortableSession.capture(InventorySessionWithUncertainty(source(), emptyList()))
        val record = ShelfScanRecordEntity(31, session.id, .1f, .2f, .5f, .6f, .9f, 0,
            skuId = "a", embeddingBlob = byteArrayOf(1, 2, 3))
        return PortableInventorySnapshot(PortableInventorySnapshot.VERSION, listOf(session), listOf(record),
            listOf(ProductCatalogEntity("a", "Fixture item", updatedAt = 1)),
            listOf(PortablePhoto(session.id, 24L, "a".repeat(64))))
    }

    @Test fun restoreKeepsInventoryButNeverReplaysOldDelivery() {
        for (status in listOf("LOCAL_ONLY", "HELD", "QUEUED", "FAILED", "SENDING", "UNCERTAIN", "SYNCED", "UNKNOWN")) {
            val portable = PortableSession.capture(InventorySessionWithUncertainty(source(status), emptyList()))
            val restored = portable.freshRestoreInsert()
            assertEquals(0L, restored.id)
            assertEquals("رف", restored.shelfLocation)
            assertEquals(12, restored.totalCount)
            assertEquals(2, restored.depthMultiplier)
            assertNull(restored.photoPath)
            assertNull(restored.syncConnectionId)
            assertNull(restored.syncRecipientLabel)
            assertNull(restored.lastSyncedAt)
            assertEquals(0L, restored.syncRevision)
            val possible = status !in setOf("LOCAL_ONLY", "HELD")
            assertEquals(if (possible) "UNCERTAIN" else "HELD", restored.syncStatus)
            assertEquals(if (possible) UNKNOWN_SYNC_CONNECTION else null, portable.restoredUncertainty(91L)?.connectionKey)
            assertNull(portable.restoredUncertainty(91L)?.recipientLabel)
            assertEquals(if (possible) 91L else null, portable.restoredUncertainty(91L)?.sessionId)
        }
        val heldWithHistory = PortableSession.capture(InventorySessionWithUncertainty(source("HELD", false),
            listOf(SyncUncertainRecipientEntity(17, "old-id", "old-recipient"))))
        assertEquals("UNCERTAIN", heldWithHistory.freshRestoreInsert().syncStatus)
        assertEquals(UNKNOWN_SYNC_CONNECTION, heldWithHistory.restoredUncertainty(91L)?.connectionKey)
    }

    @Test fun exactPhotoEntryAndLinkedRecordsAreValidated() {
        val snapshot = snapshot()
        snapshot.validate()
        assertEquals("photos/session_17.jpg", snapshot.photos.single().entryName)
        assertArrayEquals(byteArrayOf(1, 2, 3), snapshot.records.single().embeddingBlob)
        assertEquals(17L, snapshot.records.single().sessionId)
    }

    @Test fun restoreAllocatesFreshRecordIdentityWithoutChangingArchiveGraph() {
        val archived = snapshot().records.single()
        val restored = archived.freshRestoreInsert(91L)
        assertEquals(0L, restored.id)
        assertEquals(91L, restored.sessionId)
        assertEquals(31L, archived.id)
        assertEquals(17L, archived.sessionId)
        assertEquals(archived.x1, restored.x1, 0f)
        assertEquals(archived.confidence, restored.confidence, 0f)
        assertArrayEquals(archived.embeddingBlob, restored.embeddingBlob)
    }

    @Test fun invalidOrIncompleteGraphIsRejected() {
        val s = snapshot()
        fun rejects(value: PortableInventorySnapshot) {
            try { value.validate(); fail("Invalid backup graph was admitted") }
            catch (_: IllegalArgumentException) { }
        }
        rejects(s.copy(version = 2))
        rejects(s.copy(sessions = s.sessions + s.sessions))
        rejects(s.copy(records = listOf(s.records.single().copy(sessionId = 18))))
        rejects(s.copy(records = s.records + s.records))
        rejects(s.copy(catalog = s.catalog + s.catalog))
        rejects(s.copy(photos = emptyList()))
        rejects(s.copy(photos = s.photos + s.photos))
        rejects(s.copy(photos = listOf(s.photos.single().copy(sha256 = "../escape"))))
        rejects(s.copy(photos = listOf(s.photos.single().copy(byteCount = Long.MAX_VALUE))))
        rejects(s.copy(records = listOf(s.records.single().copy(x1 = Float.NaN))))
        rejects(s.copy(sessions = listOf(s.sessions.single().copy(depthMultiplier = 0))))
    }
}
