package com.shelfpulse.ai.nativebridge

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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
    private const val LOCK = ".packaged-cache.lock"
    private const val MARKER = "stage-owner.txt"
    private const val MAX_ROOT_ENTRIES = 256
    private const val MAX_MARKER_BYTES = 256
    private const val MARKER_PREFIX = "SHELFPULSE_PACKAGED_STAGE_V1\n"
    private val stageName = Regex("stage-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val shaPattern = Regex("[0-9a-f]{64}")
    private val leaves = setOf(PARAM, BIN)
    private val stageLeaves = leaves + MARKER
    // Avoid opening a second same-process channel on an already held file
    // lock (closing such a channel may release process locks on some systems).
    private val processAdmission = AtomicBoolean(false)

    class RepairSlotsExhausted : IllegalStateException("No safe packaged model repair slot")

    data class PairPaths(val param: Path, val bin: Path)
    private data class Fingerprint(val size: Long, val sha256: String)
    private data class StageOwner(val name: String, val paramSha256: String, val binSha256: String)
    internal enum class SlotState { ABSENT, VERIFIED, OCCUPIED_INVALID, INDETERMINATE }
    internal data class SlotSelection(val index: Int, val reuse: Boolean)

    /** Only an affirmative initial absence or deterministic mismatch is classified as such. */
    internal fun probeSlot(
        initialAttributes: () -> BasicFileAttributes,
        verify: (BasicFileAttributes) -> Boolean
    ): SlotState {
        val attributes = try {
            initialAttributes()
        } catch (_: NoSuchFileException) {
            return SlotState.ABSENT
        } catch (_: Exception) {
            return SlotState.INDETERMINATE
        }
        return try {
            if (verify(attributes)) SlotState.VERIFIED else SlotState.OCCUPIED_INVALID
        } catch (_: Exception) {
            // Including a file disappearing after initial presence: retryable,
            // not proof that the occupied slot is persistently malformed.
            SlotState.INDETERMINATE
        }
    }

    internal fun selectSlot(inspect: (Int) -> SlotState): SlotSelection {
        var available: Int? = null
        var indeterminate = false
        repeat(REPAIR_SLOTS) { slot ->
            when (inspect(slot)) {
                SlotState.ABSENT -> { if (available == null) available = slot }
                SlotState.VERIFIED -> return SlotSelection(slot, reuse = true)
                SlotState.OCCUPIED_INVALID -> Unit
                SlotState.INDETERMINATE -> indeterminate = true
            }
        }
        available?.let { return SlotSelection(it, reuse = false) }
        check(!indeterminate) { "Packaged cache verification incomplete" }
        throw RepairSlotsExhausted()
    }

    /** Current APK streams must be reopened for staged extraction if not cached. */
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
        check(processAdmission.compareAndSet(false, true)) { "Packaged cache is busy" }
        try {
            val root = ownedDirectory(base.resolve(ROOT))
            return prepareWithLock(root, expectedParam, expectedBin, openParam, openBin)
        } finally {
            processAdmission.set(false)
        }
    }

    private fun prepareWithLock(
        root: Path,
        expectedParam: Fingerprint,
        expectedBin: Fingerprint,
        openParam: () -> InputStream,
        openBin: () -> InputStream
    ): PairPaths {
        // Only one extraction/reaper owns this canonical namespace across
        // processes. A concurrent caller fails promptly rather than waiting.
        val lockPath = root.resolve(LOCK)
        if (!Files.notExists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            require(Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) && lockPath.toRealPath() == lockPath) {
                "Invalid packaged cache lock"
            }
        }
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            require(Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) && lockPath.toRealPath() == lockPath) {
                "Invalid packaged cache lock"
            }
            val lock = checkNotNull(channel.tryLock()) { "Packaged cache is busy" }
            try {
                require(Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) && lockPath.toRealPath() == lockPath) {
                    "Invalid packaged cache lock"
                }
                reapAbandonedStages(root)
                return prepareLocked(root, expectedParam, expectedBin, openParam, openBin)
            } finally {
                lock.release()
            }
        }
    }

    private fun prepareLocked(
        root: Path,
        expectedParam: Fingerprint,
        expectedBin: Fingerprint,
        openParam: () -> InputStream,
        openBin: () -> InputStream
    ): PairPaths {
        // The namespace version is an extraction-policy version, not the APK
        // version. Identical verified bundles are reusable across APK updates.
        val prefix = "pair-${expectedParam.sha256}-${expectedBin.sha256}-"

        // Every re-use is tied to both current APK fingerprints. Invalid or
        // unexpected existing directories are never deleted/replaced. Use one
        // of a small fixed number of repair slots or fail closed.
        val selection = selectSlot { slot -> inspectPair(root.resolve(prefix + slot), expectedParam, expectedBin) }
        val target = root.resolve(prefix + selection.index)
        if (selection.reuse) return PairPaths(target.resolve(PARAM), target.resolve(BIN))
        require(root.toFile().usableSpace >= expectedParam.size + expectedBin.size + FREE_MARGIN) {
            "Insufficient private space for bundled pair"
        }
        val staged = Files.createDirectory(root.resolve("stage-${UUID.randomUUID()}"))
        try {
            // A crash before this forced receipt can leave only a tiny
            // unknown stage; no large writes start without exact ownership.
            writeStageMarker(staged, expectedParam, expectedBin)
            copyVerified(staged.resolve(PARAM), expectedParam, MAX_PARAM, openParam)
            copyVerified(staged.resolve(BIN), expectedBin, MAX_BIN, openBin)
            check(inspectPair(staged, expectedParam, expectedBin, staged.fileName.toString()) == SlotState.VERIFIED) {
                "Staged bundled pair verification failed"
            }
            // Same-parent promotion, never request replacement or fall back to
            // individual final-file writes. Revalidate after promotion.
            check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) { "Packaged model slot occupied" }
            Files.move(staged, target)
            // Move the receipt with the pair so a process stop never leaves a
            // large markerless stage. A residual valid final receipt is safe
            // to verify on a later startup; it is never reaped as a stage.
            try {
                Files.delete(target.resolve(MARKER))
            } catch (_: Exception) {
                // Keep exact receipt and independently verify the final pair.
            }
            check(inspectPair(target, expectedParam, expectedBin) == SlotState.VERIFIED) { "Promoted bundled pair verification failed" }
            return PairPaths(target.resolve(PARAM), target.resolve(BIN))
        } finally {
            discardOwnStage(staged)
        }
    }

    private fun ownedDirectory(path: Path): Path {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(path)
            } catch (_: FileAlreadyExistsException) {
                // Another process may have created our namespace; validate it.
            }
        }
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

    private fun inspectPair(
        directory: Path,
        param: Fingerprint,
        bin: Fingerprint,
        requiredStageName: String? = null
    ): SlotState = probeSlot(
        initialAttributes = { attributes(directory) },
        verify = { attrs -> verifyPresentPair(directory, attrs, param, bin, requiredStageName) }
    )

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    /** False only for an observed deterministic mismatch; I/O exceptions propagate to probeSlot. */
    private fun verifyPresentPair(
        directory: Path,
        attributes: BasicFileAttributes,
        param: Fingerprint,
        bin: Fingerprint,
        requiredStageName: String?
    ): Boolean {
        if (!attributes.isDirectory || directory.toRealPath() != directory) return false
        Files.newDirectoryStream(directory).use { entries ->
            val names = mutableSetOf<String>()
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (name !in stageLeaves || !names.add(name)) return false
            }
            if (names != leaves && names != stageLeaves) return false
            if (MARKER in names) {
                val owner = readStageOwnerStrict(directory.resolve(MARKER)) ?: return false
                if (owner.paramSha256 != param.sha256 || owner.binSha256 != bin.sha256 ||
                    (requiredStageName != null && owner.name != requiredStageName)) return false
            } else if (requiredStageName != null) {
                return false
            }
        }
        return matches(directory.resolve(PARAM), param, MAX_PARAM) &&
            matches(directory.resolve(BIN), bin, MAX_BIN)
    }

    private fun matches(path: Path, expected: Fingerprint, max: Long): Boolean {
        val attrs = attributes(path)
        if (!attrs.isRegularFile || attrs.size() != expected.size) return false
        return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
            readBounded(it, max) == expected
        }
    }

    private fun markerBytes(owner: StageOwner): ByteArray =
        (MARKER_PREFIX + owner.name + "\n" + owner.paramSha256 + "\n" +
            owner.binSha256 + "\n").toByteArray(Charsets.US_ASCII)

    private fun writeStageMarker(stage: Path, param: Fingerprint, bin: Fingerprint) {
        val name = stage.fileName.toString()
        check(stageName.matches(name))
        val owner = StageOwner(name, param.sha256, bin.sha256)
        FileChannel.open(stage.resolve(MARKER), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val bytes = ByteBuffer.wrap(markerBytes(owner))
            while (bytes.hasRemaining()) check(channel.write(bytes) > 0) { "Packaged stage receipt write stalled" }
            channel.force(true)
        }
    }

    /** Strict bounded no-follow receipt check; unknown or unreadable ownership is never deleted. */
    private fun readStageOwner(path: Path): StageOwner? =
        try { readStageOwnerStrict(path) } catch (_: Exception) { null }

    private fun readStageOwnerStrict(path: Path): StageOwner? {
        if (!attributes(path).isRegularFile) return null
        return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(MAX_MARKER_BYTES + 1)
                var size = 0
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count == -1) break
                    require(count in 1..(buffer.size - size))
                    size += count
                }
                if (size > MAX_MARKER_BYTES) return null
                val bytes = buffer.copyOf(size)
                val text = bytes.toString(Charsets.US_ASCII)
                if (!text.startsWith(MARKER_PREFIX)) return null
                val fields = text.removePrefix(MARKER_PREFIX).split('\n')
                if (fields.size != 4 || fields[3].isNotEmpty() ||
                    !stageName.matches(fields[0]) || !shaPattern.matches(fields[1]) ||
                    !shaPattern.matches(fields[2])) return null
                val owner = StageOwner(fields[0], fields[1], fields[2])
                if (bytes.contentEquals(markerBytes(owner))) owner else null
        }
    }

    /** Caller exclusively owns the cache lock. Never inspect final slot contents here. */
    private fun reapAbandonedStages(root: Path) {
        val candidates = Files.newDirectoryStream(root).use { stream ->
            val owned = mutableListOf<Pair<Path, StageOwner>>()
            var entries = 0
            for (entry in stream) {
                check(++entries <= MAX_ROOT_ENTRIES) { "Packaged cache namespace exceeds scan limit" }
                if (stageName.matches(entry.fileName.toString()) &&
                    Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) && entry.toRealPath() == entry) {
                    val owner = readStageOwner(entry.resolve(MARKER))
                    if (owner != null && owner.name == entry.fileName.toString()) owned.add(entry to owner)
                }
            }
            owned
        }
        // Enumeration must complete before any deletion. A valid receipt is
        // still insufficient if any unexpected or non-regular leaf exists.
        candidates.forEach { (stage, owner) ->
            // Recheck the exact receipt both before and after leaf enumeration.
            // The cooperative lock covers the entire read and removal operation.
            requireAbandonedOwner(stage, owner)
            discardStage(stage, owner)
        }
    }

    private fun requireAbandonedOwner(stage: Path, owner: StageOwner) {
        check(Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS) && stage.toRealPath() == stage &&
            stage.fileName.toString() == owner.name && readStageOwner(stage.resolve(MARKER)) == owner) {
            "Abandoned packaged stage ownership changed"
        }
    }

    /** Our exact in-memory stage may be markerless only before any large write. */
    private fun discardOwnStage(stage: Path) = discardStage(stage, null)

    /** Remove only fixed ordinary leaves of this exact owned staging directory. */
    private fun discardStage(stage: Path, expectedOwner: StageOwner?) {
        if (Files.notExists(stage, LinkOption.NOFOLLOW_LINKS)) return
        check(Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS) && stage.toRealPath() == stage) {
            "Unexpected packaged model staging directory"
        }
        val entries = Files.newDirectoryStream(stage).use { stream ->
            val owned = mutableListOf<Path>()
            for (entry in stream) {
                check(entry.fileName.toString() in stageLeaves && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    "Unexpected packaged model staging entry"
                }
                owned.add(entry)
            }
            owned
        }
        if (expectedOwner != null) requireAbandonedOwner(stage, expectedOwner)
        // Retain the receipt until all large bytes are gone, so interruption
        // of cleanup itself remains reclaimable. No recursive deletion.
        entries.filter { it.fileName.toString() != MARKER }.forEach { Files.deleteIfExists(it) }
        if (entries.any { it.fileName.toString() == MARKER }) Files.deleteIfExists(stage.resolve(MARKER))
        Files.deleteIfExists(stage)
    }
}
