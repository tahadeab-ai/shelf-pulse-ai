package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PortableInventoryMetadataCodecTest {
    private fun fixture() = PortableInventorySnapshot(
        PortableInventorySnapshot.VERSION,
        listOf(PortableSession(5, 1234, "رف 🛒", 8, "Fixture", "SNAP_AND_VERIFY",
            12, 8, 2, 300L, "0123", "منتج", 10, 3.50, 2, true, true)),
        listOf(ShelfScanRecordEntity(7, 5, .1f, .2f, .8f, .9f, .91f, 4, 3, true,
            "0123", byteArrayOf(0, 1, -1))),
        listOf(ProductCatalogEntity("0123", "منتج", "Brand", 10, 3.50, 5678)),
        listOf(PortablePhoto(5, 2048L, "a".repeat(64)))
    )

    @Test fun roundTripIsExactAndPreservesArabicAndBinaryFields() {
        val original = fixture()
        val encoded = PortableInventoryMetadataCodec.encode(original)
        val recovered = PortableInventoryMetadataCodec.decodeAuthenticatedFrame(encoded)
        assertEquals(original.sessions, recovered.sessions)
        assertEquals(original.catalog, recovered.catalog)
        assertEquals(original.photos, recovered.photos)
        // Entity equality deliberately excludes geometry, confidence and track fields.
        val a = original.records.single()
        val b = recovered.records.single()
        assertEquals(a.id, b.id)
        assertEquals(a.sessionId, b.sessionId)
        assertEquals(a.x1, b.x1, 0f)
        assertEquals(a.y1, b.y1, 0f)
        assertEquals(a.x2, b.x2, 0f)
        assertEquals(a.y2, b.y2, 0f)
        assertEquals(a.confidence, b.confidence, 0f)
        assertEquals(a.classId, b.classId)
        assertEquals(a.trackId, b.trackId)
        assertEquals(a.isManual, b.isManual)
        assertEquals(a.skuId, b.skuId)
        assertArrayEquals(a.embeddingBlob, b.embeddingBlob)
        assertArrayEquals(encoded, PortableInventoryMetadataCodec.encode(recovered))
        val local = recovered.sessions.single().restoredEntity("/trusted/local/session_5.jpg")
        assertEquals("UNCERTAIN", local.syncStatus)
        assertNull(local.syncConnectionId)
        assertNull(local.syncRecipientLabel)
    }

    @Test fun nullAndEmptyValuesAreNotConflated() {
        val s = fixture()
        val snapshot = s.copy(sessions = listOf(s.sessions.single().copy(
            barcode = null, productName = "", expectedStock = null, unitPrice = null,
            hasPhoto = false, priorDeliveryPossible = false)),
            records = listOf(s.records.single().copy(skuId = null, embeddingBlob = byteArrayOf())),
            photos = emptyList())
        val restored = PortableInventoryMetadataCodec.decodeAuthenticatedFrame(
            PortableInventoryMetadataCodec.encode(snapshot))
        assertEquals(snapshot.sessions, restored.sessions)
        assertNull(restored.records.single().skuId)
        assertArrayEquals(byteArrayOf(), restored.records.single().embeddingBlob)
        assertTrue(restored.photos.isEmpty())
        val empty = PortableInventorySnapshot(1, emptyList(), emptyList(), emptyList(), emptyList())
        assertEquals(empty, PortableInventoryMetadataCodec.decodeAuthenticatedFrame(
            PortableInventoryMetadataCodec.encode(empty)))
    }

    @Test fun malformedFramesAreRejectedWithoutReadingBeyondBounds() {
        val bytes = PortableInventoryMetadataCodec.encode(fixture())
        fun reject(frame: ByteArray) {
            try {
                PortableInventoryMetadataCodec.decodeAuthenticatedFrame(frame)
                fail("Malformed backup metadata was admitted")
            } catch (_: IllegalArgumentException) { }
        }
        for (length in 0 until bytes.size) reject(bytes.copyOf(length))
        reject(bytes + 0.toByte())
        reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(0, 0) })
        reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(4, 2) })
        reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(8, Int.MAX_VALUE) })
        reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(8, -1) })
        // First session text begins after magic, version, count, ID and timestamp.
        reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(28, Int.MAX_VALUE) })
        reject(bytes.copyOf().also { it[32] = 0xff.toByte() })
        reject(ByteArray(PortableInventoryMetadataCodec.MAX_METADATA_BYTES + 1))
    }

    @Test fun writerEnforcesTotalMetadataBudgetAcrossValidIndividualRecords() {
        val s = fixture()
        val records = (1L..130L).map { id ->
            s.records.single().copy(id = id,
                embeddingBlob = ByteArray(PortableInventorySnapshot.MAX_EMBEDDING_BYTES))
        }
        val oversized = s.copy(records = records)
        oversized.validate()
        try {
            PortableInventoryMetadataCodec.encode(oversized)
            fail("Oversized metadata was admitted")
        } catch (_: IllegalArgumentException) { }
    }
}
