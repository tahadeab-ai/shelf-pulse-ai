package com.shelfpulse.ai.nativebridge

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Bundled APK assets only. Never reads or changes the historical filesDir/models
 * directory. The APK streams are fingerprinted afresh before any cache access;
 * neither a prior version nor any arbitrary local pair is a fallback source.
 * Byte integrity is not model compatibility or a redistribution authorization.
 */
internal object PackagedModelCache {
    private const val ROOT = "packaged_ncnn_v1"
    private const val PARAM = "model.ncnn.param"
    private const val BIN = "model.ncnn.bin"
    private const val MAX_PARAM = 1024L * 1024L
    private const val MAX_BIN = 32L * 1024L * 1024L
    private const val FREE_MARGIN = 32L * 1024L * 1024L
    private const val REPAIR_SLOTS = 3
    private val leaves = setOf(PARAM, BIN)

    data class PairPaths(val param: Path, val bin: Path)
    private data class Fingerprint(val size: Long, val sha256: String)

    /** Current APK streams must be reopened for staged extraction if not cached. */
    @Synchronized
    fun prepare(
        filesDir: Path,
        version: Long,
        openParam: () -> InputStream,
        openBin: () -> InputStream
    ): PairPaths {
        require(version > 0) { "Invalid APK version" }
        // Even a verified existing cache cannot substitute for missing APK assets.
        val expectedParam = openParam().use { readBounded(it, MAX_PARAM) }
        val expectedBin = openBin().use { readBounded(it, MAX_BIN) }
        val base = filesDir.toAbsolutePath().normalize()
        require(Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) &&
            base.toRealPath() == base) { "Invalid private files directory" }
        val root = ownedDirectory(base.resolve(ROOT))
        // The namespace version is an extraction-policy version, not the APK
        // version. Identical verified bundles are reusable across APK updates.
        val prefix = "pair-${expectedParam.sha256}-${expectedBin.sha256}-"

        // Every re-use is tied to both current APK fingerprints. Invalid or
        // unexpected existing directories are never deleted/replaced. Use one
        // of a small fixed number of repair slots or fail closed.
        var available: Path? = null
        repeat(REPAIR_SLOTS) { slot ->
            val target = root.resolve(prefix + slot)
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (available == null) available = target
            } else if (verifiedPair(target, expectedParam, expectedBin)) {
                return PairPaths(target.resolve(PARAM), target.resolve(BIN))
            }
        }
        val target = checkNotNull(available) { "No safe packaged model repair slot" }
        require(root.toFile().usableSpace >= expectedParam.size + expectedBin.size + FREE_MARGIN) {
            "Insufficient private space for bundled pair"
        }
        val staged = Files.createTempDirectory(root, "stage-")
        try {
            copyVerified(staged.resolve(PARAM), expectedParam, MAX_PARAM, openParam)
            copyVerified(staged.resolve(BIN), expectedBin, MAX_BIN, openBin)
            check(verifiedPair(staged, expectedParam, expectedBin)) { "Staged bundled pair verification failed" }
            // Same-parent promotion, never request replacement or fall back to
            // individual final-file writes. Revalidate after promotion.
            check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) { "Packaged model slot occupied" }
            Files.move(staged, target)
            check(verifiedPair(target, expectedParam, expectedBin)) { "Promoted bundled pair verification failed" }
            return PairPaths(target.resolve(PARAM), target.resolve(BIN))
        } finally {
            discardOwnStage(staged)
        }
    }

    private fun ownedDirectory(path: Path): Path {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(path)
        require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && path.toRealPath() == path) {
            "Invalid packaged model directory"
        }
        return path
    }

    private fun copyVerified(path: Path, expected: Fingerprint, max: Long, open: () -> InputStream) {
        open().use { input ->
            FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                val actual = readBounded(input, max, output)
                check(actual == expected) { "Bundled asset changed during extraction" }
                output.force(true)
            }
        }
    }

    private fun readBounded(input: InputStream, max: Long, output: FileChannel? = null): Fingerprint {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val want = minOf(buffer.size.toLong(), max + 1 - size).toInt()
            check(want > 0) { "Bundled asset exceeds byte limit" }
            val n = input.read(buffer, 0, want)
            if (n == -1) break
            require(n in 1..want) { "Invalid bundled asset stream read" }
            size += n
            require(size <= max) { "Bundled asset exceeds byte limit" }
            digest.update(buffer, 0, n)
            if (output != null) {
                val bytes = ByteBuffer.wrap(buffer, 0, n)
                while (bytes.hasRemaining()) check(output.write(bytes) > 0) { "Bundled asset write stalled" }
            }
        }
        require(size > 0) { "Empty bundled asset" }
        val sha = digest.digest().joinToString("") {
            val byte = it.toInt() and 0xff
            "0123456789abcdef"[byte ushr 4].toString() + "0123456789abcdef"[byte and 15]
        }
        return Fingerprint(size, sha)
    }

    private fun verifiedPair(directory: Path, param: Fingerprint, bin: Fingerprint): Boolean = try {
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && directory.toRealPath() == directory)
        Files.newDirectoryStream(directory).use { entries ->
            val names = mutableSetOf<String>()
            for (entry in entries) {
                check(entry.fileName.toString() in leaves && names.add(entry.fileName.toString()))
            }
            check(names == leaves)
        }
        matches(directory.resolve(PARAM), param, MAX_PARAM) &&
            matches(directory.resolve(BIN), bin, MAX_BIN)
    } catch (_: Exception) {
        false
    }

    private fun matches(path: Path, expected: Fingerprint, max: Long): Boolean {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != expected.size) return false
        return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
            readBounded(it, max) == expected
        }
    }

    /** Remove only fixed ordinary files in this exact newly-created staging directory. */
    private fun discardOwnStage(stage: Path) {
        if (Files.notExists(stage, LinkOption.NOFOLLOW_LINKS)) return
        check(Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS) && stage.toRealPath() == stage) {
            "Unexpected packaged model staging directory"
        }
        val entries = Files.newDirectoryStream(stage).use { stream ->
            val owned = mutableListOf<Path>()
            for (entry in stream) {
                check(entry.fileName.toString() in leaves && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    "Unexpected packaged model staging entry"
                }
                owned.add(entry)
            }
            owned
        }
        entries.forEach { Files.deleteIfExists(it) }
        Files.deleteIfExists(stage)
    }
}
