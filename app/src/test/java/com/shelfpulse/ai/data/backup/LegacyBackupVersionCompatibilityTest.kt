package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Test-only old-reader compatibility, not production legacy code. */
class LegacyBackupVersionCompatibilityTest {
    private val password = "Synthetic test passphrase only".toCharArray()
    private val photoBytes = byteArrayOf(1, 2, 3, 4, 5)
    private val photoHash = MessageDigest.getInstance("SHA-256").digest(photoBytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun ordinary() = PortableSession(1, 10, "Shelf", 0, "fixture", "SNAP_VERIFY",
        0, 0, 1, 12, null, null, null, null, 1, false, false)

    private fun mixed() = PortableInventorySnapshot(2,
        listOf(ordinary(), ordinary().copy(id = 2, mode = MANUAL_SNAP_MODE, totalCount = 2,
            tileCount = 0, durationMs = 0, depthMultiplier = 2, hasPhoto = true)),
        listOf(ShelfScanRecordEntity(8, 2, .1f, .2f, .15f, .25f, 0f, 0, -1, true)),
        emptyList(), listOf(PortablePhoto(2, photoBytes.size.toLong(), photoHash)))

    private fun legacy(value: PortableInventorySnapshot) = LegacyPortableInventorySnapshot(1,
        value.sessions.map { s -> LegacyPortableSession(s.id, s.timestamp, s.shelfLocation,
            s.totalCount, s.operatorNotes, s.mode, s.rawBoxCount, s.mergedBoxCount, s.tileCount,
            s.durationMs, s.barcode, s.productName, s.expectedStock, s.unitPrice,
            s.depthMultiplier, s.hasPhoto, s.priorDeliveryPossible) },
        value.records, value.catalog, value.photos.map { LegacyPortablePhoto(it.sessionId, it.byteCount, it.sha256) })

    private class OldStaging : LegacyPortableInventoryArchive.PhotoStaging {
        var calls = 0
        var discarded = false
        override fun stage(descriptor: LegacyPortablePhoto, bytes: ByteArray) { calls++ }
        override fun discard() { discarded = true }
    }
    private class NewStaging : PortableInventoryArchive.PhotoStaging {
        var calls = 0
        var discarded = false
        override fun stage(descriptor: PortablePhoto, bytes: ByteArray) { calls++ }
        override fun discard() { discarded = true }
    }
    private fun newArchive(value: PortableInventorySnapshot) = ByteArrayOutputStream().also {
        PortableInventoryArchive.write(it, password, value, { ByteArrayInputStream(photoBytes) })
    }.toByteArray()
    private fun oldArchive(value: LegacyPortableInventorySnapshot) = ByteArrayOutputStream().also {
        LegacyPortableInventoryArchive.write(it, password, value, { ByteArrayInputStream(photoBytes) })
    }.toByteArray()

    @Test fun noManualBytesAndEncryptedArchivesAreBidirectionallyCompatible() {
        val normal = PortableInventorySnapshot(1, listOf(ordinary()), emptyList(), emptyList(), emptyList())
        assertArrayEquals(LegacyPortableInventoryMetadataCodec.encode(legacy(normal)),
            PortableInventoryMetadataCodec.encode(normal))
        val oldRead = LegacyPortableInventoryArchive.read(ByteArrayInputStream(newArchive(normal)), password, OldStaging())
        assertEquals("SNAP_VERIFY", oldRead.sessions.single().mode)
        val freshRead = PortableInventoryArchive.read(ByteArrayInputStream(oldArchive(legacy(normal))), password, NewStaging())
        assertEquals(normal, freshRead)
    }

    @Test fun actualOldReaderRejectsAuthenticatedV2BeforePhotoStagingAndGraphAdmission() {
        val value = mixed()
        val metadata = PortableInventoryMetadataCodec.encode(value)
        try {
            // Just header: old version rejection must happen before attempting a session count.
            LegacyPortableInventoryMetadataCodec.decodeAuthenticatedFrame(metadata.copyOf(8))
            fail("Old reader admitted version 2")
        } catch (e: IllegalArgumentException) {
            assertEquals("Unsupported backup version", e.message)
        }
        val bytes = newArchive(value)
        assertEquals(1, ByteBuffer.wrap(bytes).getInt(4)) // identical crypto envelope
        val oldStaging = OldStaging()
        var graphAdmitted = false
        try {
            LegacyPortableInventoryArchive.read(ByteArrayInputStream(bytes), password, oldStaging)
            graphAdmitted = true
            fail("Old reader returned an authenticated v2 inventory graph")
        } catch (_: IllegalArgumentException) { }
        assertFalse(graphAdmitted)
        assertEquals(0, oldStaging.calls)
        assertTrue(oldStaging.discarded)
        val newStaging = NewStaging()
        val loaded = PortableInventoryArchive.read(ByteArrayInputStream(bytes), password, newStaging)
        assertEquals(2, loaded.version)
        assertEquals(MANUAL_SNAP_MODE, loaded.sessions.last().mode)
        assertEquals(1, newStaging.calls)
    }

    @Test fun authenticatedExperimentalManualV1FromActualOldWriterUpgradesOnReexport() {
        val oldBytes = oldArchive(legacy(mixed()))
        val recovered = PortableInventoryArchive.read(ByteArrayInputStream(oldBytes), password, NewStaging())
        assertEquals(1, recovered.version)
        assertEquals(MANUAL_SNAP_MODE, recovered.sessions.last().mode)
        assertEquals(MANUAL_SNAP_MODE, recovered.sessions.last().freshRestoreInsert().mode)
        val reexported = newArchive(recovered)
        val upgraded = PortableInventoryArchive.read(ByteArrayInputStream(reexported), password, NewStaging())
        assertEquals(2, upgraded.version)
        assertEquals(recovered.sessions, upgraded.sessions)
        assertEquals(0f, upgraded.records.single().confidence, 0f)
        assertTrue(upgraded.records.single().isManual)
    }
}
