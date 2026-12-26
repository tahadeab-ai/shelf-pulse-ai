package com.shelfpulse.ai.data.export

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal class AnnotatedShareCacheFullException : IOException("Annotated image share cache limit reached")

/** Owns only disposable annotated JPEG derivatives, never the original session photo. */
internal object AnnotatedShareCache {
    internal const val TTL_MS = 24L * 60 * 60 * 1000
    internal const val MAX_BYTES = 64L * 1024 * 1024
    internal const val MAX_FILES = 32
    private val ownedName = Regex(
        "shelfpulse_session_-?[0-9]{1,19}_proof_(?:-?[0-9]{1,19}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.jpg"
    )

    internal data class Policy(
        val ttlMs: Long = TTL_MS,
        val maxBytes: Long = MAX_BYTES,
        val maxFiles: Int = MAX_FILES
    ) {
        init { require(ttlMs > 0 && maxBytes > 0 && maxFiles > 0) }
    }

    internal class Owned<T> internal constructor(
        val value: T,
        private val reclaim: () -> Unit
    ) {
        private var reclaimed = false

        /** Call only for an explicitly failed handoff, not for cancel or ambiguous success. */
        @Synchronized
        fun reclaimAfterLaunchFailure() {
            if (reclaimed) return
            reclaimed = true
            reclaim()
        }
    }

    private data class Usage(val files: Int, val bytes: Long)

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    /**
     * The caller supplies the app's cache directory, not a path from a URI.
     * Do not follow a symlink in the exports directory or treat it as writable.
     */
    private fun directory(cacheDir: File, create: Boolean): Path? {
        val parent = cacheDir.toPath().toAbsolutePath().normalize()
        if (attributes(parent)?.isDirectory != true) throw IOException("Invalid private cache directory")
        val root = parent.resolve("exports")
        if (attributes(root) == null) {
            if (!create) return null
            try { Files.createDirectory(root) } catch (_: FileAlreadyExistsException) {
                // Another non-JPEG export may have created the same directory.
            }
        }
        if (attributes(root)?.isDirectory != true) throw IOException("Invalid export directory")
        return root
    }

    private fun isExpired(modifiedMs: Long, nowMs: Long, ttlMs: Long): Boolean =
        nowMs >= ttlMs && modifiedMs >= 0 && modifiedMs <= nowMs - ttlMs

    private fun addSaturated(left: Long, right: Long): Long =
        if (right < 0 || right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right

    /**
     * Startup and new exports share the same lock. An already-handed-off file
     * is not reclaimed early just because a new export needs space.
     */
    @Synchronized
    fun pruneExpired(cacheDir: File, nowMs: Long = System.currentTimeMillis(), policy: Policy = Policy()) {
        directory(cacheDir, create = false)?.let { inspectAndPrune(it, nowMs, policy) }
    }

    private fun inspectAndPrune(root: Path, nowMs: Long, policy: Policy): Usage {
        var files = 0
        var bytes = 0L
        Files.newDirectoryStream(root).use { entries ->
            for (path in entries) {
                if (!ownedName.matches(path.fileName.toString())) continue
                val attrs = attributes(path) ?: continue
                // Symlinks, directories, and unknown exports are not ours to remove.
                if (!attrs.isRegularFile) continue
                if (isExpired(attrs.lastModifiedTime().toMillis(), nowMs, policy.ttlMs)) {
                    // A failed deletion still consumes admission budget.
                    val removed = try { Files.deleteIfExists(path); true } catch (_: IOException) { false }
                    if (removed) continue
                }
                if (files < Int.MAX_VALUE) files++
                bytes = addSaturated(bytes, attrs.size())
            }
        }
        return Usage(files, bytes)
    }

    @Synchronized
    fun <T> create(
        cacheDir: File,
        sessionId: Long,
        nowMs: Long = System.currentTimeMillis(),
        policy: Policy = Policy(),
        encode: (OutputStream) -> Unit,
        publish: (File) -> T
    ): Owned<T> {
        val root = checkNotNull(directory(cacheDir, create = true))
        val usage = inspectAndPrune(root, nowMs, policy)
        if (usage.files >= policy.maxFiles || usage.bytes >= policy.maxBytes) {
            throw AnnotatedShareCacheFullException()
        }
        // UUID avoids replacing an existing share even while multiple callers export.
        val path = root.resolve("shelfpulse_session_${sessionId}_proof_${UUID.randomUUID()}.jpg")
        Files.createFile(path)
        val original = attributes(path)
        var handedOff = false
        try {
            if (original?.isRegularFile != true) throw IOException("Invalid annotated share file")
            val remaining = policy.maxBytes - usage.bytes
            val written = Files.newOutputStream(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { raw ->
                val bounded = BoundedOutput(raw, remaining)
                try { encode(bounded) } catch (failure: Exception) {
                    if (bounded.limitExceeded) throw AnnotatedShareCacheFullException()
                    throw failure
                }
                if (bounded.limitExceeded) throw AnnotatedShareCacheFullException()
                bounded.flush()
                bounded.written
            }
            val completed = attributes(path)
            if (completed?.isRegularFile != true || completed.size() != written || written <= 0 ||
                !sameFileKey(original, completed)) throw IOException("Annotated image share changed")
            val result = publish(path.toFile())
            val owned = Owned(result) {
                // The generated name is never reused; verify the exact recorded
                // file when the filesystem also supplies an inode identity.
                reclaim(cacheDir, path, completed)
            }
            handedOff = true
            return owned
        } finally {
            if (!handedOff) discardNew(root, path, original)
        }
    }

    private fun sameFileKey(expected: BasicFileAttributes, current: BasicFileAttributes): Boolean =
        expected.fileKey() == null || current.fileKey() == expected.fileKey()

    @Synchronized
    private fun reclaim(cacheDir: File, path: Path, expected: BasicFileAttributes) {
        // Best-effort cleanup on definite chooser launch failure; TTL covers IO failure.
        runCatching {
            val root = directory(cacheDir, create = false) ?: return
            if (path.parent != root || !ownedName.matches(path.fileName.toString())) return
            val current = attributes(path) ?: return
            if (current.isRegularFile && sameFileKey(expected, current) &&
                current.size() == expected.size() && current.lastModifiedTime() == expected.lastModifiedTime()) {
                Files.deleteIfExists(path)
            }
        }
    }

    private fun discardNew(root: Path, path: Path, expected: BasicFileAttributes?) {
        runCatching {
            if (attributes(root)?.isDirectory != true || path.parent != root || expected == null) return
            val current = attributes(path) ?: return
            if (current.isRegularFile && sameFileKey(expected, current)) Files.deleteIfExists(path)
        }
    }

    private class BoundedOutput(private val delegate: OutputStream, private val maximum: Long) : OutputStream() {
        var written: Long = 0
            private set

        var limitExceeded = false
            private set

        private fun reserve(amount: Int) {
            if (amount.toLong() > maximum - written) {
                limitExceeded = true
                throw AnnotatedShareCacheFullException()
            }
        }

        override fun write(b: Int) {
            reserve(1)
            delegate.write(b)
            written++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            reserve(len)
            delegate.write(b, off, len)
            written += len
        }

        override fun flush() = delegate.flush()
    }
}
