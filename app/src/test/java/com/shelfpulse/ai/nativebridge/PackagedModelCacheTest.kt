package com.shelfpulse.ai.nativebridge

import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

class PackagedModelCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val localParam = byteArrayOf(99, 10, 11)
    private val localBin = byteArrayOf(88, 12, 13, 14)
    private val bundledParam = byteArrayOf(1, 2, 3)
    private val bundledBin = byteArrayOf(4, 5, 6, 7)

    private fun files(): Path {
        val root = temporary.newFolder().canonicalFile.toPath()
        val models = Files.createDirectory(root.resolve("models"))
        Files.write(models.resolve("model.ncnn.param"), localParam)
        Files.write(models.resolve("model.ncnn.bin"), localBin)
        return root
    }

    private fun assertLegacy(root: Path) {
        assertArrayEquals(localParam, Files.readAllBytes(root.resolve("models/model.ncnn.param")))
        assertArrayEquals(localBin, Files.readAllBytes(root.resolve("models/model.ncnn.bin")))
    }

    private fun prepare(
        root: Path, version: Long = 15,
        param: ByteArray = bundledParam, bin: ByteArray = bundledBin
    ) = PackagedModelCache.prepare(root, version,
        { ByteArrayInputStream(param) }, { ByteArrayInputStream(bin) })

    private fun expectFailure(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            return
        }
        fail("Expected bundled extraction rejection")
    }

    private fun stageCount(root: Path): Int {
        val cache = root.resolve("packaged_ncnn_v1")
        if (!Files.exists(cache)) return 0
        return Files.newDirectoryStream(cache, "stage-*").use { it.count() }
    }

    @Test
    fun missingOrPartialBundleNeverUsesOrTouchesLegacyPair() {
        val root = files()
        expectFailure {
            PackagedModelCache.prepare(root, 15,
                { throw IOException("synthetic absent param") },
                { error("bin must not open after missing param") })
        }
        expectFailure {
            PackagedModelCache.prepare(root, 15,
                { ByteArrayInputStream(bundledParam) },
                { throw IOException("synthetic absent bin") })
        }
        assertFalse(Files.exists(root.resolve("packaged_ncnn_v1")))
        assertLegacy(root)
    }

    @Test
    fun completeBundlePublishesOnlyVerifiedPairAndIdenticalUpgradeReusesIt() {
        val root = files()
        val first = prepare(root, 14)
        assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(first.bin))
        assertEquals(first.param.parent, first.bin.parent)
        assertEquals(root.resolve("packaged_ncnn_v1"), first.param.parent.parent)
        assertEquals(first, prepare(root, 15))
        assertEquals(first, prepare(root, 15)) // explicit retry same bytes
        assertEquals(0, stageCount(root))
        assertLegacy(root)
    }

    @Test
    fun newBundledBytesNeverReplacePriorVersionOrLegacy() {
        val root = files()
        val first = prepare(root, 14)
        val newer = byteArrayOf(11, 22, 33)
        val second = prepare(root, 15, param = newer)
        assertNotEquals(first.param.parent, second.param.parent)
        assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(first.bin))
        assertArrayEquals(newer, Files.readAllBytes(second.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(second.bin))
        assertLegacy(root)
    }

    @Test
    fun sameVersionMissingBundleDoesNotFallBackToVerifiedCache() {
        val root = files()
        val cached = prepare(root, 15)
        expectFailure {
            PackagedModelCache.prepare(root, 15,
                { ByteArrayInputStream(bundledParam) },
                { throw IOException("synthetic missing asset on retry") })
        }
        assertArrayEquals(bundledParam, Files.readAllBytes(cached.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(cached.bin))
        assertLegacy(root)
    }

    @Test
    fun secondCopyFailureOrChangedBytesDiscardOnlyNewStage() {
        val root = files()
        val existing = prepare(root, 14)
        val newParam = byteArrayOf(30, 31)
        var opens = 0
        var closes = 0
        expectFailure {
            PackagedModelCache.prepare(root, 15, { ByteArrayInputStream(newParam) }, {
                opens++
                if (opens == 1) ByteArrayInputStream(bundledBin)
                else object : InputStream() {
                    override fun read(): Int = throw IOException("synthetic second copy failure")
                    override fun close() { closes++ }
                }
            })
        }
        assertEquals(2, opens)
        assertEquals(1, closes)
        assertEquals(0, stageCount(root))

        opens = 0
        expectFailure {
            PackagedModelCache.prepare(root, 15, { ByteArrayInputStream(newParam) }, {
                opens++
                ByteArrayInputStream(if (opens == 1) bundledBin else byteArrayOf(1, 1, 1, 1))
            })
        }
        assertEquals(2, opens)
        assertEquals(0, stageCount(root))
        assertArrayEquals(bundledParam, Files.readAllBytes(existing.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(existing.bin))
        assertLegacy(root)
    }

    @Test
    fun tamperedCacheUsesBoundedFreshSlotAndNeverOverwritesExistingBytes() {
        val root = files()
        val first = prepare(root)
        val damaged = byteArrayOf(9, 9, 9)
        Files.write(first.param, damaged)
        val repaired = prepare(root)
        assertNotEquals(first.param.parent, repaired.param.parent)
        assertArrayEquals(damaged, Files.readAllBytes(first.param))
        assertArrayEquals(bundledParam, Files.readAllBytes(repaired.param))
        assertArrayEquals(bundledBin, Files.readAllBytes(repaired.bin))
        assertEquals(repaired, prepare(root, 16))
        Files.write(repaired.param, damaged)
        val third = prepare(root, 16)
        Files.write(third.param, damaged)
        expectFailure { prepare(root, 16) }
        assertArrayEquals(damaged, Files.readAllBytes(first.param))
        assertArrayEquals(damaged, Files.readAllBytes(repaired.param))
        assertArrayEquals(damaged, Files.readAllBytes(third.param))
        assertEquals(0, stageCount(root))
        assertLegacy(root)
    }

    @Test
    fun emptyOversizeInvalidVersionAndStalledReadFailBeforeCacheCreation() {
        val root = files()
        expectFailure { prepare(root, version = 0) }
        expectFailure { prepare(root, param = byteArrayOf()) }
        expectFailure { prepare(root, param = ByteArray(1024 * 1024 + 1)) }
        expectFailure {
            PackagedModelCache.prepare(root, 15, {
                object : InputStream() {
                    override fun read(): Int = 0
                    override fun read(b: ByteArray, off: Int, len: Int): Int = 0
                }
            }, { error("bin not opened after stalled read") })
        }
        assertFalse(Files.exists(root.resolve("packaged_ncnn_v1")))
        assertLegacy(root)
    }

    @Test
    fun symbolicCacheRootCannotRedirectToLegacyModelDirectory() {
        val root = files()
        try {
            Files.createSymbolicLink(root.resolve("packaged_ncnn_v1"), root.resolve("models"))
        } catch (unsupported: UnsupportedOperationException) {
            assumeNoException(unsupported)
        } catch (unavailable: java.nio.file.FileSystemException) {
            assumeNoException(unavailable)
        }
        expectFailure { prepare(root) }
        assertLegacy(root)
    }

    @Test
    fun unexpectedEntryInOwnedSlotIsNotTouchedOrAccepted() {
        val root = files()
        val first = prepare(root)
        val sentinel = first.param.parent.resolve("foreign.txt")
        val foreign = byteArrayOf(20, 21)
        Files.write(sentinel, foreign)
        val next = prepare(root)
        assertNotEquals(first.param.parent, next.param.parent)
        assertArrayEquals(foreign, Files.readAllBytes(sentinel))
        assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
        assertLegacy(root)
    }
}
