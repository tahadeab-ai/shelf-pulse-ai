package com.shelfpulse.ai.nativebridge

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.BuildConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.nio.file.LinkOption
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android filesystem behavior, using only tiny synthetic test-private bytes. */
@RunWith(AndroidJUnit4::class)
class PackagedModelPreservationAndroidFixtureTest {
    private val tag = "ShelfPreserveQA"
    private val localParam = byteArrayOf(99, 10, 11)
    private val localBin = byteArrayOf(88, 12, 13, 14)
    private val bundledParam = byteArrayOf(1, 2, 3)
    private val bundledBin = byteArrayOf(4, 5, 6, 7)

    private fun marker(name: String) { Log.i(tag, "SHELFPULSE_PRESERVATION_ANDROID_$name") }
    private fun assertUnmapped() {
        assertFalse(File("/proc/self/maps").useLines { rows ->
            rows.any { it.contains("lib_shelfpulse_native.so") }
        })
    }
    private fun assertAbsent(path: Path) {
        assertTrue(Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
    }
    private fun children(root: Path): List<String> =
        Files.newDirectoryStream(root).use { rows -> rows.map { it.fileName.toString() }.sorted() }
    private fun assertCachePairs(cache: Path, count: Int) {
        val lock = cache.resolve(".packaged-cache.lock")
        assertTrue(Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS))
        assertEquals(0L, Files.size(lock))
        val entries = children(cache)
        assertEquals(count, entries.count { it.startsWith("pair-") })
        assertEquals(count + 1, entries.size)
    }
    private fun stageName(n: Int) = "stage-00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private fun markerBytes(name: String): ByteArray =
        ("SHELFPULSE_PACKAGED_STAGE_V1\n" + name + "\n" + sha(bundledParam) + "\n" + sha(bundledBin) + "\n")
            .toByteArray(Charsets.US_ASCII)
    private fun assertLegacy(legacy: Path) {
        assertEquals(listOf("model.ncnn.bin", "model.ncnn.param"), children(legacy))
        assertArrayEquals(localParam, Files.readAllBytes(legacy.resolve("model.ncnn.param")))
        assertArrayEquals(localBin, Files.readAllBytes(legacy.resolve("model.ncnn.bin")))
    }
    private fun expectFailure(block: () -> Unit) {
        try { block() } catch (_: Exception) { return }
        fail("Expected bundled extraction rejection")
    }
    private fun assertManualUnavailable(context: Context) {
        for (refresh in listOf(false, true)) {
            val status = ModelAssetValidator.prepareModels(context, refresh)
            assertFalse(status.isReady)
            assertNull(status.paramPath)
            assertNull(status.binPath)
        }
    }

    @Test fun verifyPackagedModelPreservationOnly() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("preservationFixture"))
        val context = instrumentation.targetContext
        assertEquals("com.shelfpulse.ai.emulator", context.packageName)
        assertEquals(35, Build.VERSION.SDK_INT)
        assertTrue(BuildConfig.MODEL_FREE)
        assertTrue(File(context.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
        assertUnmapped()
        marker("BOOTSTRAP_UNMAPPED")

        // The real freshly installed app has no model directories, and direct
        // ordinary/Retry entry points must not create them.
        val actualFiles = context.filesDir.canonicalFile.toPath()
        val actualLegacy = actualFiles.resolve("models")
        val actualCache = actualFiles.resolve("packaged_ncnn_v1")
        assertAbsent(actualLegacy)
        assertAbsent(actualCache)
        assertManualUnavailable(context)
        assertAbsent(actualLegacy)
        assertAbsent(actualCache)

        // All synthetic sentinel and cache bytes live in our own disposable
        // noBackupFilesDir child, never in application model/data paths.
        val root = Files.createTempDirectory(context.noBackupFilesDir.canonicalFile.toPath(),
            "packaged-preservation-fixture-")
        val legacy = Files.createDirectory(root.resolve("models"))
        val cache = root.resolve("packaged_ncnn_v1")
        val createdPairs = linkedSetOf<Path>()
        val createdStages = linkedMapOf<Path, Set<String>>()
        var residualPair: Path? = null
        Files.write(legacy.resolve("model.ncnn.param"), localParam)
        Files.write(legacy.resolve("model.ncnn.bin"), localBin)
        try {
            // A context carrying synthetic existing legacy bytes must be
            // rejected before any filesystem/version/asset/preference access.
            var accesses = 0
            val guarded = object : ContextWrapper(context) {
                override fun getFilesDir(): File {
                    accesses++
                    return root.toFile()
                }
                override fun getPackageManager(): PackageManager {
                    accesses++
                    throw AssertionError("Manual extractor accessed package metadata")
                }
                override fun getAssets(): AssetManager {
                    accesses++
                    throw AssertionError("Manual extractor accessed assets")
                }
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                    accesses++
                    throw AssertionError("Manual extractor accessed preferences")
                }
            }
            assertManualUnavailable(guarded)
            assertEquals(0, accesses)
            assertAbsent(cache)
            assertLegacy(legacy)
            assertUnmapped()
            marker("DIRECT_MANUAL_GUARD_NORMAL_AND_RETRY_NO_IO")

            expectFailure {
                PackagedModelCache.prepare(root, 14,
                    { throw IOException("synthetic absent param") },
                    { throw AssertionError("bin opened after missing param") })
            }
            expectFailure {
                PackagedModelCache.prepare(root, 15,
                    { ByteArrayInputStream(bundledParam) },
                    { throw IOException("synthetic absent bin") })
            }
            assertAbsent(cache)
            assertLegacy(legacy)
            marker("MISSING_PARTIAL_CHANGED_VERSION_PRESERVED")

            fun prepare(version: Long, param: ByteArray = bundledParam): PackagedModelCache.PairPaths =
                PackagedModelCache.prepare(root, version,
                    { ByteArrayInputStream(param) }, { ByteArrayInputStream(bundledBin) }).also {
                    createdPairs.add(it.param.parent)
                    assertEquals(it.param.parent, it.bin.parent)
                    assertEquals(cache, it.param.parent.parent)
                    assertArrayEquals(param, Files.readAllBytes(it.param))
                    assertArrayEquals(bundledBin, Files.readAllBytes(it.bin))
                }

            val first = prepare(14)
            assertEquals(first, prepare(15))
            assertEquals(first, prepare(15))
            assertCachePairs(cache, 1)
            assertLegacy(legacy)
            assertUnmapped()
            marker("COMPLETE_PAIR_AND_CROSS_VERSION_REUSE")

            expectFailure {
                PackagedModelCache.prepare(root, 15,
                    { ByteArrayInputStream(bundledParam) },
                    { throw IOException("synthetic missing bin on retry") })
            }
            var binOpens = 0
            var failedClosed = 0
            val newParam = byteArrayOf(9, 8, 7)
            expectFailure {
                PackagedModelCache.prepare(root, 16,
                    { ByteArrayInputStream(newParam) }, {
                        binOpens++
                        if (binOpens == 1) ByteArrayInputStream(bundledBin)
                        else object : InputStream() {
                            override fun read(): Int = throw IOException("synthetic copy failure")
                            override fun close() { failedClosed++ }
                        }
                    })
            }
            assertEquals(2, binOpens)
            assertEquals(1, failedClosed)
            assertCachePairs(cache, 1)
            assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
            assertArrayEquals(bundledBin, Files.readAllBytes(first.bin))
            assertLegacy(legacy)
            marker("RETRY_MISSING_AND_COPY_FAILURE_PRESERVED")

            val changed = prepare(16, newParam)
            assertNotEquals(first.param.parent, changed.param.parent)
            assertArrayEquals(bundledParam, Files.readAllBytes(first.param))
            val corrupted = byteArrayOf(42, 43, 44)
            Files.write(first.param, corrupted)
            val repair = prepare(16)
            assertNotEquals(first.param.parent, repair.param.parent)
            assertArrayEquals(corrupted, Files.readAllBytes(first.param))
            assertArrayEquals(bundledBin, Files.readAllBytes(first.bin))
            assertArrayEquals(newParam, Files.readAllBytes(changed.param))
            assertEquals(repair, prepare(17))
            assertCachePairs(cache, 3)
            assertLegacy(legacy)
            assertUnmapped()
            marker("CHANGED_BUNDLE_AND_CORRUPT_SLOT_PRESERVED_REPAIRED")

            // Simulate an interrupted process with its exact forced-receipt
            // protocol and a tiny incomplete pair; no real model bytes.
            val owned = Files.createDirectory(cache.resolve(stageName(1)))
            createdStages[owned] = setOf("stage-owner.txt", "model.ncnn.param")
            Files.write(owned.resolve("stage-owner.txt"), markerBytes(stageName(1)))
            val partial = byteArrayOf(7)
            Files.write(owned.resolve("model.ncnn.param"), partial)
            val unknown = Files.createDirectory(cache.resolve(stageName(2)))
            createdStages[unknown] = setOf("model.ncnn.param")
            val unknownBytes = byteArrayOf(29)
            Files.write(unknown.resolve("model.ncnn.param"), unknownBytes)
            val foreign = Files.createDirectory(cache.resolve(stageName(3)))
            createdStages[foreign] = setOf("stage-owner.txt", "model.ncnn.bin")
            val foreignMarker = markerBytes(stageName(4))
            val foreignBytes = byteArrayOf(30)
            Files.write(foreign.resolve("stage-owner.txt"), foreignMarker)
            Files.write(foreign.resolve("model.ncnn.bin"), foreignBytes)

            // A separate channel in this process checks lock-overlap denial.
            // This is not a multi-process or real power-loss experiment.
            FileChannel.open(cache.resolve(".packaged-cache.lock"), StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS).use { channel ->
                val lock = checkNotNull(channel.tryLock())
                try {
                    expectFailure { prepare(17) }
                    assertTrue(lock.isValid)
                    assertArrayEquals(partial, Files.readAllBytes(owned.resolve("model.ncnn.param")))
                    assertArrayEquals(markerBytes(stageName(1)), Files.readAllBytes(owned.resolve("stage-owner.txt")))
                    assertArrayEquals(unknownBytes, Files.readAllBytes(unknown.resolve("model.ncnn.param")))
                    assertArrayEquals(foreignBytes, Files.readAllBytes(foreign.resolve("model.ncnn.bin")))
                } finally {
                    lock.release()
                }
            }
            marker("HELD_LOCK_DENIES_REAPER")
            assertEquals(repair, prepare(17))
            assertAbsent(owned)
            assertArrayEquals(unknownBytes, Files.readAllBytes(unknown.resolve("model.ncnn.param")))
            assertArrayEquals(foreignMarker, Files.readAllBytes(foreign.resolve("stage-owner.txt")))
            assertArrayEquals(foreignBytes, Files.readAllBytes(foreign.resolve("model.ncnn.bin")))
            assertEquals(3, children(cache).count { it.startsWith("pair-") })
            assertLegacy(legacy)
            assertUnmapped()
            marker("OWNED_ORPHAN_REAPED_UNKNOWN_PRESERVED")

            // Simulate interruption after complete directory promotion but
            // before owned marker cleanup. Valid matching receipt is retained.
            residualPair = repair.param.parent
            val receipt = repair.param.parent.resolve("stage-owner.txt")
            val matching = markerBytes(stageName(5))
            Files.write(receipt, matching, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            assertEquals(repair, prepare(18))
            assertArrayEquals(matching, Files.readAllBytes(receipt))
            assertArrayEquals(corrupted, Files.readAllBytes(first.param))
            assertArrayEquals(newParam, Files.readAllBytes(changed.param))
            assertArrayEquals(unknownBytes, Files.readAllBytes(unknown.resolve("model.ncnn.param")))
            assertLegacy(legacy)
            assertUnmapped()
            marker("RESIDUAL_FINAL_RECEIPT_REUSED")
        } finally {
            // Delete only our explicitly returned pair directories and
            // fixed synthetic leaves. Unknown entries fail the fixture;
            // no recursive deletion or traversal of app data.
            for ((directory, allowed) in createdStages) {
                if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) continue
                assertEquals(cache, directory.parent)
                val entries = children(directory)
                assertTrue(entries.all { it in allowed })
                for (name in entries) {
                    val path = directory.resolve(name)
                    assertTrue(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    Files.delete(path)
                }
                Files.delete(directory)
            }
            for (directory in createdPairs) {
                assertEquals(cache, directory.parent)
                if (directory == residualPair) {
                    val receipt = directory.resolve("stage-owner.txt")
                    if (!Files.notExists(receipt, LinkOption.NOFOLLOW_LINKS)) {
                        assertTrue(Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS))
                        Files.delete(receipt)
                    }
                }
                assertEquals(listOf("model.ncnn.bin", "model.ncnn.param"), children(directory))
                Files.delete(directory.resolve("model.ncnn.param"))
                Files.delete(directory.resolve("model.ncnn.bin"))
                Files.delete(directory)
            }
            if (!Files.notExists(cache, LinkOption.NOFOLLOW_LINKS)) {
                val lock = cache.resolve(".packaged-cache.lock")
                assertTrue(Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS))
                assertEquals(0L, Files.size(lock))
                Files.delete(lock)
                Files.delete(cache)
            }
            Files.delete(legacy.resolve("model.ncnn.param"))
            Files.delete(legacy.resolve("model.ncnn.bin"))
            Files.delete(legacy)
            Files.delete(root)
        }
        assertAbsent(root)
        assertAbsent(actualLegacy)
        assertAbsent(actualCache)
        assertUnmapped()
        marker("COMPLETE_UNMAPPED_AND_ROOT_REMOVED")
    }
}
