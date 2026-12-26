package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class PortableInventoryArchiveTest {
    private val passphrase = "عبارة مرور طويلة fixture 29".toCharArray()
    private val photos = linkedMapOf(5L to byteArrayOf(1, 2, 3, 4), 6L to byteArrayOf(5, 6, 7, 8))

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun fixture(): PortableInventorySnapshot {
        val first = PortableSession(5, 1234, "رف", 8, "private fixture", "SNAP_AND_VERIFY",
            12, 8, 2, 300L, "0123", "منتج", 10, 3.50, 2, true, true)
        return PortableInventorySnapshot(1,
            listOf(first, first.copy(id = 6, priorDeliveryPossible = false)),
            listOf(ShelfScanRecordEntity(7, 5, .1f, .2f, .8f, .9f, .91f, 4,
                skuId = "0123", embeddingBlob = byteArrayOf(0, 1, -1))),
            listOf(ProductCatalogEntity("0123", "منتج", "Brand", 10, 3.50, 5678)),
            photos.map { (id, bytes) -> PortablePhoto(id, bytes.size.toLong(), sha256(bytes)) })
    }

    private class Staging : PortableInventoryArchive.PhotoStaging {
        val staged = linkedMapOf<Long, ByteArray>()
        var calls = 0
        var discarded = false

        override fun stage(descriptor: PortablePhoto, bytes: ByteArray) {
            calls++
            staged[descriptor.sessionId] = bytes.copyOf()
        }

        override fun discard() {
            discarded = true
            staged.clear()
        }
    }

    private fun archive(): ByteArray = ByteArrayOutputStream().also { output ->
        PortableInventoryArchive.write(output, passphrase, fixture(),
            openPhoto = { ByteArrayInputStream(photos.getValue(it)) })
    }.toByteArray()

    @Test fun archiveRoundTripAuthenticatesGraphAndExactPhotosWithFreshSalt() {
        val first = archive()
        val second = archive()
        // Fixed header positions: 8 bytes magic/version, 16 bytes random salt.
        assertFalse(first.copyOfRange(8, 24).contentEquals(second.copyOfRange(8, 24)))
        assertFalse(first.contentEquals(second))
        val staging = Staging()
        val recovered = PortableInventoryArchive.read(ByteArrayInputStream(first), passphrase, staging)
        val original = fixture()
        assertArrayEquals(PortableInventoryMetadataCodec.encode(original),
            PortableInventoryMetadataCodec.encode(recovered))
        assertEquals(photos.keys, staging.staged.keys)
        photos.forEach { (id, bytes) -> assertArrayEquals(bytes, staging.staged[id]) }
        assertFalse(staging.discarded)
        assertEquals("UNCERTAIN", recovered.sessions.first().freshRestoreInsert().syncStatus)
        assertNull(recovered.sessions.first().freshRestoreInsert().syncConnectionId)
    }

    @Test fun wrongPasswordHeaderLengthAndMetadataTamperNeverStagePhotos() {
        val bytes = archive()
        fun rejected(candidate: ByteArray, password: CharArray = passphrase) {
            val staging = Staging()
            try {
                PortableInventoryArchive.read(ByteArrayInputStream(candidate), password, staging)
                fail("Invalid archive admitted")
            } catch (_: IllegalArgumentException) { }
            assertTrue(staging.discarded)
            assertEquals(0, staging.calls)
            assertTrue(staging.staged.isEmpty())
        }
        rejected(bytes, "incorrect fixture passphrase".toCharArray())
        rejected(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(4, 2) })
        rejected(bytes.copyOf().also { it[8] = (it[8].toInt() xor 1).toByte() })
        rejected(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(32, Int.MAX_VALUE) })
        rejected(bytes.copyOf().also { it[36] = (it[36].toInt() xor 1).toByte() })
    }

    @Test fun photoTamperReorderingTruncationAndTrailingBytesDiscardEntireStaging() {
        val bytes = archive()
        val metadataSize = ByteBuffer.wrap(bytes).getInt(32)
        val firstPhoto = 36 + metadataSize + 16
        val photoFrameBytes = 4 + 16
        fun rejected(candidate: ByteArray, expectedStagedCalls: Int) {
            val staging = Staging()
            try {
                PortableInventoryArchive.read(ByteArrayInputStream(candidate), passphrase, staging)
                fail("Invalid archive admitted")
            } catch (_: IllegalArgumentException) { }
            assertTrue(staging.discarded)
            assertEquals(expectedStagedCalls, staging.calls)
            assertTrue(staging.staged.isEmpty())
        }
        rejected(bytes.copyOf().also {
            val secondPhoto = firstPhoto + photoFrameBytes
            it[secondPhoto] = (it[secondPhoto].toInt() xor 1).toByte()
        }, 1)
        val reordered = bytes.copyOf()
        bytes.copyInto(reordered, firstPhoto, firstPhoto + photoFrameBytes, firstPhoto + 2 * photoFrameBytes)
        bytes.copyInto(reordered, firstPhoto + photoFrameBytes, firstPhoto, firstPhoto + photoFrameBytes)
        rejected(reordered, 0)
        rejected(bytes.copyOf(bytes.size - 1), 2)
        rejected(bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }, 2)
        rejected(bytes + 0.toByte(), 2)
    }

    @Test fun cancellationAfterStagedPhotoDiscardsAndPropagates() {
        val bytes = archive()
        val staging = Staging()
        try {
            PortableInventoryArchive.read(ByteArrayInputStream(bytes), passphrase, staging,
                checkCancelled = { if (staging.calls > 0) throw CancellationException("Fixture stop") })
            fail("Cancellation swallowed")
        } catch (_: CancellationException) { }
        assertEquals(1, staging.calls)
        assertTrue(staging.discarded)
        assertTrue(staging.staged.isEmpty())
    }

    @Test fun exportRejectsChangedPhotoRatherThanWritingValidFooter() {
        val output = ByteArrayOutputStream()
        try {
            PortableInventoryArchive.write(output, passphrase, fixture(),
                openPhoto = { ByteArrayInputStream(byteArrayOf(0, 0, 0, 0)) })
            fail("Changed source photo accepted")
        } catch (_: IllegalArgumentException) { }
        val staging = Staging()
        try {
            PortableInventoryArchive.read(ByteArrayInputStream(output.toByteArray()), passphrase, staging)
            fail("Partial export was accepted")
        } catch (_: IllegalArgumentException) { }
        assertTrue(staging.discarded)
        assertEquals(0, staging.calls)
    }

    @Test fun mixedManualArchiveKeepsEnvelopeV1AndAuthenticatesV2Metadata() {
        val ordinary = fixture()
        val manual = ordinary.sessions.last().copy(mode = MANUAL_SNAP_MODE, totalCount = 2,
            rawBoxCount = 0, mergedBoxCount = 0, tileCount = 0, durationMs = 0)
        val marker = ordinary.records.single().copy(id = 8, sessionId = manual.id,
            confidence = 0f, isManual = true, trackId = -1, embeddingBlob = null)
        val mixed = ordinary.copy(version = PortableInventorySnapshot.MANUAL_VERSION,
            sessions = listOf(ordinary.sessions.first(), manual), records = ordinary.records + marker)
        val bytes = ByteArrayOutputStream().also { output ->
            PortableInventoryArchive.write(output, passphrase, mixed,
                openPhoto = { ByteArrayInputStream(photos.getValue(it)) })
        }.toByteArray()
        assertEquals(1, ByteBuffer.wrap(bytes).getInt(4))
        val staging = Staging()
        val restored = PortableInventoryArchive.read(ByteArrayInputStream(bytes), passphrase, staging)
        assertEquals(2, restored.version)
        assertEquals(mixed.sessions, restored.sessions)
        assertEquals(photos.keys, staging.staged.keys)
        assertEquals("UNCERTAIN", restored.sessions.first().freshRestoreInsert().syncStatus)
        assertEquals("HELD", restored.sessions.last().freshRestoreInsert().syncStatus)
        assertEquals(MANUAL_SNAP_MODE, restored.sessions.last().freshRestoreInsert().mode)
        assertNull(restored.sessions.last().freshRestoreInsert().syncConnectionId)
        assertTrue(restored.records.last().isManual)
        assertEquals(0f, restored.records.last().confidence, 0f)
        fun reject(candidate: ByteArray, password: CharArray) {
            val failed = Staging()
            try {
                PortableInventoryArchive.read(ByteArrayInputStream(candidate), password, failed)
                fail("Invalid manual archive admitted")
            } catch (_: IllegalArgumentException) { }
            assertTrue(failed.discarded)
            assertEquals(0, failed.calls)
        }
        reject(bytes, "wrong fixture passphrase".toCharArray())
        reject(bytes.copyOf().also { it[36] = (it[36].toInt() xor 1).toByte() }, passphrase)
    }
}
