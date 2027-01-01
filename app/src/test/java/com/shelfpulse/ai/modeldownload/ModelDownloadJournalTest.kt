package com.shelfpulse.ai.modeldownload

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelDownloadJournalTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun newBase() = temporary.newFolder().toPath().toRealPath()
    private fun root(base: Path) = base.resolve("fixture_catalog_journal_v1")
    private fun fixture(base: Path) = ModelDownloadJournal.SyntheticFixture(base)
    private fun receipt(revision: Long, digest: Char = 'a') =
        ModelCatalogContract.Receipt(revision, digest.toString().repeat(64))
    private fun available(f: ModelDownloadJournal.SyntheticFixture, revision: Long,
        version: String = "1.0.0", digest: Char = 'a', model: Char = 'b') =
        f.observe(ModelDownloadJournal.Kind.AVAILABLE, receipt(revision, digest), version,
            model.toString().repeat(64))
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected journal rejection") }
        catch (_: ModelDownloadJournal.Rejected) {}
    }
    private fun pending(action: () -> Unit) {
        try { action(); fail("Expected unresolved journal") }
        catch (_: ModelDownloadJournal.Pending) {}
    }

    @Test fun monotonicReceiptAndExactCurrentExplicitRecheck() {
        val base = newBase()
        val first = fixture(base)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(first, 2))
        val before = Files.readAllBytes(root(base).resolve("0001.record"))
        // Simulated process restart: no ephemeral selection until a fresh
        // explicit observation has supplied the exact catalog again.
        val restarted = fixture(base)
        reject { restarted.downloadExplicit { fail("No selected action") } }
        reject { available(restarted, 1) }
        reject { available(restarted, 2, digest = 'c') }
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(restarted, 2))
        assertArrayEquals(before, Files.readAllBytes(root(base).resolve("0001.record")))
        assertEquals("settled", restarted.downloadExplicit { "settled" })
        // No files were produced by this synthetic journal-only transaction.
        // Status is a historical receipt requiring current pair reproof,
        // not a success claim for verified files or native activation.
        assertTrue(Files.notExists(base.resolve("fixture_downloaded_ncnn_v1")))
        assertEquals(ModelDownloadJournal.Status.PREPARED_RECEIPT_REVIEW, available(fixture(base), 2))
        reject { restarted.downloadExplicit { fail("Selection consumed") } }
        assertTrue(Files.notExists(root(base).resolve("0004.record"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun signedEmptyAndIncompatibleAdvanceReceiptWithoutSilentDowngrade() {
        val base = newBase()
        val f = fixture(base)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(f, 1, "2.0.0"))
        f.downloadExplicit { Unit }
        assertEquals(ModelDownloadJournal.Status.NO_MODEL,
            f.observe(ModelDownloadJournal.Kind.EMPTY, receipt(2, 'c')))
        reject { available(f, 1, "2.0.0") }
        reject { available(f, 2, "2.0.0", 'c') }
        assertEquals(ModelDownloadJournal.Status.INCOMPATIBLE,
            f.observe(ModelDownloadJournal.Kind.INCOMPATIBLE, receipt(3, 'd')))
        // Same verified digest can be re-evaluated after app compatibility
        // changes, but a lower model version cannot be prepared.
        assertEquals(ModelDownloadJournal.Status.BLOCKED_VERSION,
            available(f, 3, "1.9.9", 'd'))
        reject { f.downloadExplicit { fail("Downgrade denied") } }
        assertEquals(ModelDownloadJournal.Status.BLOCKED_VERSION,
            available(f, 4, "2.0.0", 'e', 'f'))
        assertEquals(ModelDownloadJournal.Status.RETAINED_PAIR_REVIEW,
            available(f, 5, "2.0.0", '1', 'b'))
        reject { f.downloadExplicit { fail("No duplicate same model version") } }
        assertEquals(ModelDownloadJournal.Status.AVAILABLE,
            available(f, 6, "2.0.1", '2', 'f'))
    }

    @Test fun inflightIsDurableBeforeWorkAndCrashOrCancellationCannotReset() {
        val base = newBase()
        val f = fixture(base)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(f, 1))
        try {
            f.downloadExplicit {
                assertTrue(String(Files.readAllBytes(root(base).resolve("0002.record")), Charsets.UTF_8).contains("\nIN_FLIGHT\n"))
                pending { fixture(base).idle() }
                pending { available(fixture(base), 2, digest = 'd') }
                throw CancellationException("synthetic unknown settlement")
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        pending { fixture(base).idle() }
        pending { available(fixture(base), 1) }
        reject { f.downloadExplicit { fail("Consumed selection") } }
        assertTrue(Files.notExists(root(base).resolve("0003.record"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun exactEpochRejectsStaleSelectionBeforeWork() {
        val base = newBase()
        val older = fixture(base)
        val newer = fixture(base)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(older, 1))
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(newer, 2, "1.0.1", 'c', 'd'))
        reject { older.downloadExplicit { fail("Stale epoch dispatched") } }
        assertEquals(7, newer.downloadExplicit { 7 })
        assertTrue(String(Files.readAllBytes(root(base).resolve("0004.record")), Charsets.UTF_8).contains("\nPREPARED\n"))
    }

    @Test fun tornOrUnknownOrTamperedChainNeverOverwritesAndHolds() {
        val base = newBase()
        val f = fixture(base)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(f, 1))
        val first = root(base).resolve("0001.record")
        val original = Files.readAllBytes(first)
        val unknown = Files.write(root(base).resolve("0002.record"), byteArrayOf(1, 2))
        reject { fixture(base).idle() }
        reject { available(fixture(base), 2, digest = 'd') }
        assertArrayEquals(original, Files.readAllBytes(first))
        assertArrayEquals(byteArrayOf(1, 2), Files.readAllBytes(unknown))
        val other = newBase()
        val g = fixture(other)
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(g, 1))
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(g, 2, digest = 'c'))
        val record = root(other).resolve("0001.record")
        val tampered = String(Files.readAllBytes(record), Charsets.UTF_8).replace("a".repeat(64), "d".repeat(64)).toByteArray()
        Files.write(record, tampered)
        reject { fixture(other).idle() }
        assertArrayEquals(tampered, Files.readAllBytes(record))
    }

    @Test fun actualSyntheticPairStoreCompletesBeforePreparedAndPreservesLegacy() {
        val base = newBase()
        val old = Files.createDirectory(base.resolve("models")).resolve("model.ncnn.bin")
        Files.write(old, byteArrayOf(9))
        val production = Files.createDirectory(base.resolve("download_catalog_journal_v1"))
        val sentinel = Files.write(production.resolve("sentinel"), byteArrayOf(7))
        val p = "7767517\n1 1\nInput data 0 1 in\n".toByteArray()
        val b = byteArrayOf(1, 2, 3)
        val f = fixture(base)
        val spec = DownloadedPairStore.SyntheticSpec("1.0.0", receipt(1), p.size.toLong(),
            ModelCatalogContract.digest(p), b.size.toLong(), ModelCatalogContract.digest(b),
            "b".repeat(64), "c".repeat(64))
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, f.observePair(spec))
        reject {
            f.preparePairExplicit(DownloadedPairStore.SyntheticFixture(), base, spec.copy(binSha256 = "d".repeat(64)), {},
                { fail("Mismatched pair must never open"); error("unreachable") },
                { fail("Mismatched pair must never open"); error("unreachable") })
        }
        assertTrue(Files.notExists(root(base).resolve("0002.record")))
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, f.observePair(spec))
        val pair = f.preparePairExplicit(DownloadedPairStore.SyntheticFixture(), base, spec, {}, {
            assertTrue(String(Files.readAllBytes(root(base).resolve("0002.record")), Charsets.UTF_8).contains("\nIN_FLIGHT\n"))
            assertTrue(Files.notExists(root(base).resolve("0003.record")))
            ByteArrayInputStream(p)
        }, {
            assertTrue(Files.notExists(root(base).resolve("0003.record")))
            ByteArrayInputStream(b)
        })
        assertArrayEquals(p, Files.readAllBytes(pair.param))
        assertArrayEquals(b, Files.readAllBytes(pair.bin))
        assertTrue(String(Files.readAllBytes(root(base).resolve("0003.record")), Charsets.UTF_8).contains("\nPREPARED\n"))
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(old))
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(sentinel))
    }

    @Test fun failedInflightFsyncNeverDispatchesAndRestartSeesHold() {
        val base = newBase()
        var armed = false
        val f = ModelDownloadJournal.SyntheticFixture(base) {
            if (armed && Files.exists(root(base).resolve("0002.record"))) error("Synthetic directory sync failure")
        }
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(f, 1))
        armed = true
        pending { f.downloadExplicit { fail("Before durable IN_FLIGHT must not dispatch") } }
        pending { f.idle() }
        pending { fixture(base).idle() }
        assertTrue(String(Files.readAllBytes(root(base).resolve("0002.record")), Charsets.UTF_8).contains("\nIN_FLIGHT\n"))
    }

    @Test fun boundedJournalReservesBothTransitionRowsBeforeAnyPairWork() {
        val base = newBase()
        val f = fixture(base)
        for (revision in 1L..62L) {
            assertEquals(ModelDownloadJournal.Status.NO_MODEL,
                f.observe(ModelDownloadJournal.Kind.EMPTY, receipt(revision)))
        }
        assertEquals(ModelDownloadJournal.Status.AVAILABLE, available(f, 63))
        reject { f.downloadExplicit { fail("No capacity for durable completion") } }
        assertTrue(Files.notExists(root(base).resolve("0064.record"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(ModelDownloadJournal.Status.NO_MODEL,
            f.observe(ModelDownloadJournal.Kind.EMPTY, receipt(64)))
        reject { f.idle() }
    }
}
