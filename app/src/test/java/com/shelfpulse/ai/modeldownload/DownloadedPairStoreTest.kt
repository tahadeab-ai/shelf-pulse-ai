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

class DownloadedPairStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixture = DownloadedPairStore.SyntheticFixture()
    private val param = "7767517\n1 1\nInput data 0 1 in\n".toByteArray()
    private val bin = byteArrayOf(1, 2, 3, 4)
    private fun spec(p: ByteArray = param, b: ByteArray = bin, version: String = "1.0.0") =
        DownloadedPairStore.SyntheticSpec(version, ModelCatalogContract.Receipt(1, "a".repeat(64)),
            p.size.toLong(), ModelCatalogContract.digest(p), b.size.toLong(),
            ModelCatalogContract.digest(b), "b".repeat(64), "c".repeat(64))
    private fun root(base: Path) = base.resolve("fixture_downloaded_ncnn_v1")
    private fun pending(base: Path) = root(base).resolve("pending")
    private fun prepare(base: Path, s: DownloadedPairStore.SyntheticSpec = spec(), p: ByteArray = param, b: ByteArray = bin) =
        fixture.prepare(base, s, {}, { ByteArrayInputStream(p) }, { ByteArrayInputStream(b) })
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: DownloadedPairStore.Rejected) {}
    }
    private fun absent(path: Path) = Files.notExists(path, LinkOption.NOFOLLOW_LINKS)

    @Test fun exactPairDurableReuseAndLegacyPreservation() {
        val base = temporary.newFolder().toPath().toRealPath()
        val old = Files.createDirectory(base.resolve("models")).resolve("model.ncnn.bin")
        Files.write(old, byteArrayOf(9))
        val prepared = prepare(base)
        assertArrayEquals(param, Files.readAllBytes(prepared.param))
        assertArrayEquals(bin, Files.readAllBytes(prepared.bin))
        assertTrue(String(Files.readAllBytes(prepared.receipt), Charsets.UTF_8).contains(spec().receipt.catalogSha256))
        assertTrue(absent(pending(base)))
        val reused = fixture.prepare(base, spec(), {},
            { fail("Must not reopen existing exact pair"); error("unreachable") },
            { fail("Must not reopen existing exact pair"); error("unreachable") })
        assertEquals(prepared, reused)
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(old))
    }

    @Test fun corruptShortInvalidHeaderAndCancellationNeverPromote() {
        val base = temporary.newFolder().toPath().toRealPath()
        reject { prepare(base, b = byteArrayOf(1, 2, 3, 9)) }
        assertTrue(absent(pending(base)))
        reject { prepare(base, b = bin.copyOf(2)) }
        assertTrue(absent(pending(base)))
        val badParam = "invalid\n1 1\n".toByteArray()
        reject { prepare(base, spec(p = badParam), p = badParam) }
        assertTrue(absent(pending(base)))
        try {
            fixture.prepare(base, spec(), {},
                { ByteArrayInputStream(param) }, { throw CancellationException("synthetic") })
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(absent(pending(base)))
        Files.newDirectoryStream(root(base)).use { entries ->
            assertEquals(listOf(".downloaded-pair.lock"), entries.map { it.fileName.toString() })
        }
        assertArrayEquals(bin, Files.readAllBytes(prepare(base).bin))
    }

    @Test fun unexpectedStageLeafRetainsAllExactInputsAndBlocksRetry() {
        val base = temporary.newFolder().toPath().toRealPath()
        val unknown = pending(base).resolve("unknown")
        reject {
            fixture.prepare(base, spec(), {}, { ByteArrayInputStream(param) }, {
                Files.write(unknown, byteArrayOf(7))
                ByteArrayInputStream(bin)
            })
        }
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(unknown))
        assertArrayEquals(param, Files.readAllBytes(pending(base).resolve(ModelCatalogContract.PARAM_FILE)))
        assertArrayEquals(bin, Files.readAllBytes(pending(base).resolve(ModelCatalogContract.BIN_FILE)))
        assertTrue(Files.isRegularFile(pending(base).resolve("pair-receipt.txt")))
        reject { prepare(base) }
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(unknown))
    }

    @Test fun staleAndSymlinkAndHardlinkAreNeverAdoptedOrDeleted() {
        val base = temporary.newFolder().toPath().toRealPath()
        val stale = Files.createDirectories(pending(base)).resolve("unknown")
        Files.write(stale, byteArrayOf(5))
        reject { prepare(base) }
        assertArrayEquals(byteArrayOf(5), Files.readAllBytes(stale))
        val second = temporary.newFolder().toPath().toRealPath()
        val outside = Files.createDirectory(second.resolve("outside"))
        val old = Files.write(outside.resolve("sentinel"), byteArrayOf(8))
        Files.createSymbolicLink(root(second), outside)
        reject { prepare(second) }
        assertTrue(Files.isSymbolicLink(root(second)))
        assertArrayEquals(byteArrayOf(8), Files.readAllBytes(old))
        val third = temporary.newFolder().toPath().toRealPath()
        val existing = prepare(third)
        val hard = Files.createLink(third.resolve("other-link"), existing.bin)
        reject { prepare(third) }
        assertArrayEquals(bin, Files.readAllBytes(hard))
        assertArrayEquals(bin, Files.readAllBytes(existing.bin))
    }

    @Test fun existingCorruptionReceiptConflictAndCapacityNeverOverwrite() {
        val base = temporary.newFolder().toPath().toRealPath()
        val first = prepare(base)
        reject { prepare(base, spec(version = "1.0.1")) }
        assertArrayEquals(bin, Files.readAllBytes(first.bin))
        val other = byteArrayOf(5, 6)
        val second = prepare(base, spec(b = other, version = "1.0.2"), b = other)
        assertNotEquals(first.bin, second.bin)
        val third = byteArrayOf(9, 8)
        reject { prepare(base, spec(b = third, version = "1.0.3"), b = third) }
        assertArrayEquals(bin, Files.readAllBytes(first.bin))
        assertArrayEquals(other, Files.readAllBytes(second.bin))
        Files.write(first.bin, byteArrayOf(9, 9, 9, 9))
        reject { prepare(base) }
        assertArrayEquals(byteArrayOf(9, 9, 9, 9), Files.readAllBytes(first.bin))
        assertArrayEquals(other, Files.readAllBytes(second.bin))
    }

    @Test fun competingAdmissionAndReplacedStageIdentityNeverWriteForeignBytes() {
        val base = temporary.newFolder().toPath().toRealPath()
        var checked = false
        val normal = fixture.prepare(base, spec(), {}, {
            reject { prepare(base) }
            checked = true
            ByteArrayInputStream(param)
        }, { ByteArrayInputStream(bin) })
        assertTrue(checked)
        assertArrayEquals(bin, Files.readAllBytes(normal.bin))
        val second = temporary.newFolder().toPath().toRealPath()
        val original = pending(second).resolve(ModelCatalogContract.PARAM_FILE)
        val moved = second.resolve("original-retained")
        reject {
            fixture.prepare(second, spec(), {}, { ByteArrayInputStream(param) }, {
                Files.move(original, moved)
                Files.write(original, byteArrayOf(9))
                ByteArrayInputStream(bin)
            })
        }
        assertArrayEquals(param, Files.readAllBytes(moved))
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(original))
        reject { prepare(second) }
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(original))
    }

    @Test fun syntheticFixtureNeverTouchesProductionNamespace() {
        val base = temporary.newFolder().toPath().toRealPath()
        val production = Files.createDirectory(base.resolve("downloaded_ncnn_v1"))
        val sentinel = Files.write(production.resolve("untouched"), byteArrayOf(8, 9))
        val prepared = prepare(base)
        assertTrue(prepared.param.startsWith(root(base)))
        assertFalse(prepared.param.startsWith(production))
        assertArrayEquals(byteArrayOf(8, 9), Files.readAllBytes(sentinel))
        Files.newDirectoryStream(production).use { entries ->
            assertEquals(listOf("untouched"), entries.map { it.fileName.toString() })
        }
    }

    @Test fun failedPostRemovalSyncLatchesUncertainCleanupAndDeniesNewAdmission() {
        val base = temporary.newFolder().toPath().toRealPath()
        var syncCalls = 0
        val failing = DownloadedPairStore.SyntheticFixture {
            syncCalls++
            // Actual current synthetic stage was already removed; fail only
            // its root durability confirmation, not the initial transfer.
            assertTrue(absent(pending(base)))
            error("Synthetic parent fsync unavailable")
        }
        try {
            failing.prepare(base, spec(), {}, { ByteArrayInputStream(param) }, {
                ByteArrayInputStream(byteArrayOf(1, 2))
            })
            fail("Expected cleanup pending")
        } catch (_: DownloadedPairStore.CleanupPending) {}
        assertEquals(1, syncCalls)
        assertTrue(absent(pending(base)))
        var opened = 0
        try {
            failing.prepare(base, spec(), {}, {
                opened++
                ByteArrayInputStream(param)
            }, {
                opened++
                ByteArrayInputStream(bin)
            })
            fail("Expected retained process quarantine")
        } catch (_: DownloadedPairStore.CleanupPending) {}
        assertEquals(0, opened)
        assertEquals(1, syncCalls)
        Files.newDirectoryStream(root(base)).use { entries ->
            assertEquals(listOf(".downloaded-pair.lock"), entries.map { it.fileName.toString() })
        }
    }
}
