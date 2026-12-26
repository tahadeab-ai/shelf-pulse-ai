package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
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
        val local = recovered.sessions.single().freshRestoreInsert()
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

    @Test fun manualMetadataUsesV2WhileLegacyManualV1IsReadAndUpgraded() {
        val original = fixture()
        val manual = original.sessions.single().copy(id = 6, mode = MANUAL_SNAP_MODE,
            totalCount = 2, rawBoxCount = 0, mergedBoxCount = 0, tileCount = 0, durationMs = 0,
            hasPhoto = false, priorDeliveryPossible = false)
        val marker = original.records.single().copy(id = 8, sessionId = 6, confidence = 0f,
            isManual = true, trackId = -1, embeddingBlob = null)
        val mixed = CapturedInventoryRows(original.sessions + manual, original.records + marker,
            original.catalog, emptyMap()).snapshot(original.photos)
        assertEquals(PortableInventorySnapshot.MANUAL_VERSION, mixed.version)
        val onlyManual = CapturedInventoryRows(listOf(manual), listOf(marker),
            emptyList(), emptyMap()).snapshot(emptyList())
        assertEquals(2, onlyManual.version)
        assertEquals(listOf(manual), PortableInventoryMetadataCodec.decodeAuthenticatedFrame(
            PortableInventoryMetadataCodec.encode(onlyManual)).sessions)
        val bytes = PortableInventoryMetadataCodec.encode(mixed)
        assertEquals(2, ByteBuffer.wrap(bytes).getInt(4))
        val decoded = PortableInventoryMetadataCodec.decodeAuthenticatedFrame(bytes)
        assertEquals(mixed.sessions, decoded.sessions)
        assertEquals(MANUAL_SNAP_MODE, decoded.sessions.last().freshRestoreInsert().mode)
        assertEquals("HELD", decoded.sessions.last().freshRestoreInsert().syncStatus)
        assertNull(decoded.sessions.last().freshRestoreInsert().syncConnectionId)
        assertTrue(decoded.records.last().isManual)
        assertEquals(0f, decoded.records.last().confidence, 0f)

        // The positional v1 experimental frame differed only in its version.
        // Crypto authentication is tested separately at the archive boundary.
        val oldManualFrame = bytes.copyOf().also { ByteBuffer.wrap(it).putInt(4, 1) }
        val legacy = PortableInventoryMetadataCodec.decodeAuthenticatedFrame(oldManualFrame)
        assertEquals(1, legacy.version)
        assertEquals(decoded.sessions, legacy.sessions)
        assertArrayEquals(bytes, PortableInventoryMetadataCodec.encode(legacy))
    }

    @Test fun nonManualMetadataStaysV1AndNoncanonicalOrUnknownVersionIsRejected() {
        val ordinary = fixture()
        val rows = CapturedInventoryRows(ordinary.sessions, ordinary.records, ordinary.catalog, emptyMap())
        assertEquals(1, rows.snapshot(ordinary.photos).version)
        val canonical = PortableInventoryMetadataCodec.encode(ordinary)
        assertEquals(1, ByteBuffer.wrap(canonical).getInt(4))
        assertArrayEquals(canonical, PortableInventoryMetadataCodec.encode(
            PortableInventoryMetadataCodec.decodeAuthenticatedFrame(canonical)))
        for (version in listOf(0, 2, 3, Int.MAX_VALUE)) {
            try {
                PortableInventoryMetadataCodec.decodeAuthenticatedFrame(canonical.copyOf().also {
                    ByteBuffer.wrap(it).putInt(4, version)
                })
                fail("Noncanonical or unknown metadata version was admitted")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
