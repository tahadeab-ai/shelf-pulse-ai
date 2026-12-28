package com.shelfpulse.ai.nativebridge

import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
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
        try {
            prepare(root, 16)
            fail("Expected typed repair-slot exhaustion")
        } catch (_: PackagedModelCache.RepairSlotsExhausted) {
            // Expected safe terminal condition, without deleting occupied slots.
        }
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

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun stageName(n: Int) = "stage-00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun markerBytes(name: String, param: ByteArray = bundledParam): ByteArray =
        ("SHELFPULSE_PACKAGED_STAGE_V1\n" + name + "\n" + sha(param) + "\n" + sha(bundledBin) + "\n")
            .toByteArray(Charsets.US_ASCII)

    private fun cacheRoot(root: Path) = Files.createDirectory(root.resolve("packaged_ncnn_v1"))
    private fun abandoned(cache: Path, n: Int): Path =
        Files.createDirectory(cache.resolve(stageName(n))).also {
            Files.write(it.resolve("stage-owner.txt"), markerBytes(stageName(n)))
            // A process may have stopped before the second file completed.
            Files.write(it.resolve("model.ncnn.param"), byteArrayOf(7))
        }

    @Test
    fun reapsOnlyMatchingOwnedStageAndRetainsUnknownOrMismatchedReceipt() {
        val root = files()
        val cache = cacheRoot(root)
        val owned = abandoned(cache, 1)
        val markerless = Files.createDirectory(cache.resolve(stageName(2)))
        Files.write(markerless.resolve("model.ncnn.param"), byteArrayOf(29))
        val mismatched = Files.createDirectory(cache.resolve(stageName(3)))
        Files.write(mismatched.resolve("stage-owner.txt"), markerBytes(stageName(4)))
        Files.write(mismatched.resolve("model.ncnn.bin"), byteArrayOf(30))
        val foreign = Files.createDirectory(cache.resolve("stage-old"))
        Files.write(foreign.resolve("foreign.txt"), byteArrayOf(31))
        val pair = prepare(root)
        assertTrue(Files.notExists(owned))
        assertArrayEquals(byteArrayOf(29), Files.readAllBytes(markerless.resolve("model.ncnn.param")))
        assertArrayEquals(byteArrayOf(30), Files.readAllBytes(mismatched.resolve("model.ncnn.bin")))
        assertArrayEquals(markerBytes(stageName(4)), Files.readAllBytes(mismatched.resolve("stage-owner.txt")))
        assertArrayEquals(byteArrayOf(31), Files.readAllBytes(foreign.resolve("foreign.txt")))
        assertArrayEquals(bundledParam, Files.readAllBytes(pair.param))
        assertLegacy(root)
    }

    @Test
    fun activeSeparateChannelLockPreventsReaperUntilReleased() {
        val root = files()
        val cache = cacheRoot(root)
        val owned = abandoned(cache, 5)
        FileChannel.open(cache.resolve(".packaged-cache.lock"), StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE).use { channel ->
            val lock = checkNotNull(channel.tryLock())
            try {
                expectFailure { prepare(root) }
                assertTrue(lock.isValid)
                assertArrayEquals(byteArrayOf(7), Files.readAllBytes(owned.resolve("model.ncnn.param")))
                assertArrayEquals(markerBytes(stageName(5)), Files.readAllBytes(owned.resolve("stage-owner.txt")))
            } finally {
                lock.release()
            }
        }
        prepare(root)
        assertTrue(Files.notExists(owned))
        assertLegacy(root)
    }

    @Test
    fun reentrantExtractionCannotOpenSecondLockOrReapLiveMarkedStage() {
        val root = files()
        var paramOpens = 0
        val pair = PackagedModelCache.prepare(root, 15, {
            paramOpens++
            if (paramOpens == 2) {
                val cache = root.resolve("packaged_ncnn_v1")
                val live = Files.newDirectoryStream(cache, "stage-*").use { it.single() }
                assertArrayEquals(markerBytes(live.fileName.toString()), Files.readAllBytes(live.resolve("stage-owner.txt")))
                expectFailure { prepare(root) }
                assertTrue(Files.isDirectory(live))
                assertArrayEquals(markerBytes(live.fileName.toString()), Files.readAllBytes(live.resolve("stage-owner.txt")))
            }
            ByteArrayInputStream(bundledParam)
        }, { ByteArrayInputStream(bundledBin) })
        assertEquals(2, paramOpens)
        assertArrayEquals(bundledParam, Files.readAllBytes(pair.param))
        assertEquals(0, stageCount(root))
        assertLegacy(root)
    }

    @Test
    fun matchingReceiptWithForeignLeafFailsClosedWithoutDeletingAnyStageFiles() {
        val root = files()
        val owned = abandoned(cacheRoot(root), 6)
        val foreign = owned.resolve("foreign.txt")
        Files.write(foreign, byteArrayOf(19))
        expectFailure { prepare(root) }
        assertArrayEquals(byteArrayOf(19), Files.readAllBytes(foreign))
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(owned.resolve("model.ncnn.param")))
        assertArrayEquals(markerBytes(stageName(6)), Files.readAllBytes(owned.resolve("stage-owner.txt")))
        assertLegacy(root)
    }

    @Test
    fun reaperNeverFollowsStageOrLeafSymlink() {
        val root = files()
        val cache = cacheRoot(root)
        val foreign = root.resolve("models")
        val linkedStage = cache.resolve(stageName(7))
        val owned = abandoned(cache, 8)
        val linkedLeaf = owned.resolve("model.ncnn.bin")
        try {
            Files.createSymbolicLink(linkedStage, foreign)
            Files.createSymbolicLink(linkedLeaf, foreign.resolve("model.ncnn.bin"))
        } catch (unsupported: UnsupportedOperationException) {
            assumeNoException(unsupported)
        } catch (unavailable: java.nio.file.FileSystemException) {
            assumeNoException(unavailable)
        }
        expectFailure { prepare(root) }
        assertTrue(Files.isSymbolicLink(linkedStage))
        assertTrue(Files.isSymbolicLink(linkedLeaf))
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(owned.resolve("model.ncnn.param")))
        assertArrayEquals(markerBytes(stageName(8)), Files.readAllBytes(owned.resolve("stage-owner.txt")))
        assertLegacy(root)
    }

    @Test
    fun residualFinalReceiptIsRetainedAndRequiresBothCurrentBundleHashes() {
        val root = files()
        val first = prepare(root)
        val receipt = first.param.parent.resolve("stage-owner.txt")
        val matching = markerBytes(stageName(9))
        Files.write(receipt, matching)
        assertEquals(first, prepare(root, 16))
        assertArrayEquals(matching, Files.readAllBytes(receipt))
        val wrong = markerBytes(stageName(9), byteArrayOf(8))
        Files.write(receipt, wrong)
        val repair = prepare(root, 16)
        assertNotEquals(first.param.parent, repair.param.parent)
        assertArrayEquals(wrong, Files.readAllBytes(receipt))
        assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
        assertLegacy(root)
    }

    @Test
    fun boundedRootEnumerationRejectsBeforeAnyAbandonedDeletion() {
        val root = files()
        val cache = cacheRoot(root)
        val owned = abandoned(cache, 10)
        for (i in 0 until 256) Files.createFile(cache.resolve("unowned-$i"))
        expectFailure { prepare(root) }
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(owned.resolve("model.ncnn.param")))
        assertArrayEquals(markerBytes(stageName(10)), Files.readAllBytes(owned.resolve("stage-owner.txt")))
        assertLegacy(root)
    }

    @Test
    fun slotProbeDistinguishesInitialAbsenceFromIndeterminateIoAndDeterministicMismatch() {
        val root = files()
        val attrs = Files.readAttributes(root, BasicFileAttributes::class.java)
        assertEquals(PackagedModelCache.SlotState.ABSENT, PackagedModelCache.probeSlot(
            { throw NoSuchFileException("synthetic absent") }, { throw AssertionError("absent slot verified") }))
        assertEquals(PackagedModelCache.SlotState.INDETERMINATE, PackagedModelCache.probeSlot(
            { throw IOException("synthetic attribute lookup failure") }, { throw AssertionError("unknown slot verified") }))
        assertEquals(PackagedModelCache.SlotState.INDETERMINATE, PackagedModelCache.probeSlot(
            { attrs }, { throw IOException("synthetic read failure") }))
        assertEquals(PackagedModelCache.SlotState.INDETERMINATE, PackagedModelCache.probeSlot(
            { attrs }, { throw NoSuchFileException("synthetic disappearance after initial presence") }))
        assertEquals(PackagedModelCache.SlotState.OCCUPIED_INVALID, PackagedModelCache.probeSlot({ attrs }, { false }))
        assertEquals(PackagedModelCache.SlotState.VERIFIED, PackagedModelCache.probeSlot({ attrs }, { true }))
    }

    @Test
    fun slotSelectionPrefersVerifiedOrSafeAbsentAndNeverMakesIndeterminatePersistent() {
        val verified = PackagedModelCache.SlotState.VERIFIED
        val absent = PackagedModelCache.SlotState.ABSENT
        val invalid = PackagedModelCache.SlotState.OCCUPIED_INVALID
        val unknown = PackagedModelCache.SlotState.INDETERMINATE
        fun select(vararg states: PackagedModelCache.SlotState) =
            PackagedModelCache.selectSlot { states[it] }
        assertEquals(PackagedModelCache.SlotSelection(2, true), select(absent, unknown, verified))
        assertEquals(PackagedModelCache.SlotSelection(1, false), select(unknown, absent, invalid))
        try {
            select(invalid, unknown, invalid)
            fail("Expected retryable indeterminate slot")
        } catch (_: PackagedModelCache.RepairSlotsExhausted) {
            fail("Indeterminate I/O must not become persistent exhaustion")
        } catch (expected: IllegalStateException) {
            assertEquals("Packaged cache verification incomplete", expected.message)
        }
        try {
            select(invalid, invalid, invalid)
            fail("Expected typed deterministic exhaustion")
        } catch (_: PackagedModelCache.RepairSlotsExhausted) {
            // Only the all affirmatively invalid case is persistent.
        }
    }
}
