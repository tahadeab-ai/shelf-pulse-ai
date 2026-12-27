package com.shelfpulse.ai.nativebridge

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Integrity-only preparation for explicitly supplied local NCNN file pairs.
 * This is not a model importer, topology parser, rights determination,
 * compatibility profile, runtime admission, or native loading API.
 */
internal object NcnnPairIntegrityVerifier {
    const val SCHEMA_VERSION = 1
    const val DECLARED_PROFILE = "shelfpulse-ncnn-pair-integrity-unqualified-v1"
    const val MAX_MANIFEST_BYTES = 16 * 1024
    const val MAX_PARAM_BYTES = 1024L * 1024L
    const val MAX_BIN_BYTES = 32L * 1024L * 1024L
    private const val MIN_FREE_BYTES = 32L * 1024L * 1024L
    private const val PARAM_LEAF = "candidate.param"
    private const val BIN_LEAF = "candidate.bin"
    private const val MANIFEST_LEAF = "integrity-manifest.json"
    private val knownLeaves = setOf(PARAM_LEAF, BIN_LEAF, MANIFEST_LEAF)
    private val shaPattern = Regex("[0-9a-f]{64}")

    data class Manifest(
        val schemaVersion: Int,
        val candidateProfileId: String,
        val paramSizeBytes: Long,
        val paramSha256: String,
        val binSizeBytes: Long,
        val binSha256: String
    ) {
        init {
            require(schemaVersion == SCHEMA_VERSION) { "Unknown integrity manifest schema" }
            require(candidateProfileId == DECLARED_PROFILE) { "Unknown unqualified candidate declaration" }
            require(paramSizeBytes in 1..MAX_PARAM_BYTES && binSizeBytes in 1..MAX_BIN_BYTES) {
                "Candidate sizes exceed integrity limits"
            }
            require(shaPattern.matches(paramSha256) && shaPattern.matches(binSha256)) {
                "Invalid candidate digest"
            }
        }

        internal fun canonicalBytes(): ByteArray =
            ("{\"schemaVersion\":$schemaVersion,\"candidateProfileId\":\"$candidateProfileId\"," +
                "\"paramSizeBytes\":$paramSizeBytes,\"paramSha256\":\"$paramSha256\"," +
                "\"binSizeBytes\":$binSizeBytes,\"binSha256\":\"$binSha256\"}\n").toByteArray(Charsets.US_ASCII)
    }

    /**
     * Only verified-bytes staging; no runnable/qualified flag. The caller must
     * close this disposable owner after use. Never promote it as an active
     * pair, or read from it after any close attempt. Previously obtained
     * paths are not revocable filesystem capabilities; callers must stop using
     * them before disposal. Failed cleanup can be retried by close().
     * No model parser is invoked here.
     */
    sealed interface VerifiedPairBytes : AutoCloseable {
        val manifest: Manifest
        val paramPath: Path
        val binPath: Path
        val manifestPath: Path
    }

    private class StagedPair(
        private val verifiedManifest: Manifest,
        private val directory: Path
    ) : VerifiedPairBytes {
        private enum class State { OPEN, CLEANUP_PENDING, CLOSED }
        private var state = State.OPEN

        override val manifest: Manifest get() = synchronized(this) {
            check(state == State.OPEN) { "Candidate staging is no longer readable" }
            verifiedManifest
        }
        override val paramPath: Path get() = synchronized(this) {
            check(state == State.OPEN) { "Candidate staging is no longer readable" }
            directory.resolve(PARAM_LEAF)
        }
        override val binPath: Path get() = synchronized(this) {
            check(state == State.OPEN) { "Candidate staging is no longer readable" }
            directory.resolve(BIN_LEAF)
        }
        override val manifestPath: Path get() = synchronized(this) {
            check(state == State.OPEN) { "Candidate staging is no longer readable" }
            directory.resolve(MANIFEST_LEAF)
        }

        @Synchronized override fun close() {
            if (state == State.CLOSED) return
            // Disposal irrevocably revokes access even if cleanup refuses an
            // unexpected entry or fails after deleting only part of the pair.
            state = State.CLEANUP_PENDING
            discard(directory)
            state = State.CLOSED
        }
    }

    /** Read and close an explicitly supplied manifest stream with a hard byte cap. */
    fun readManifest(input: InputStream, checkCancelled: () -> Unit = {}): Manifest = input.use { source ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            checkCancelled()
            val want = minOf(buffer.size, MAX_MANIFEST_BYTES + 1 - output.size())
            check(want > 0) { "Manifest exceeds byte limit" }
            val count = source.read(buffer, 0, want)
            if (count == -1) break
            require(count in 1..want) { "Invalid manifest stream read" }
            output.write(buffer, 0, count)
            require(output.size() <= MAX_MANIFEST_BYTES) { "Manifest exceeds byte limit" }
        }
        checkCancelled()
        parseManifest(output.toByteArray())
    }

    /**
     * Accept a deliberately narrow, flat JSON subset: exact keys, unsigned
     * integer literals, unescaped ASCII string tokens, JSON whitespace.
     * Reject duplicates/unknown keys and trailing content rather than relying
     * on a general JSON parser's duplicate-key or numeric coercion behavior.
     */
    fun parseManifest(bytes: ByteArray): Manifest {
        require(bytes.size in 1..MAX_MANIFEST_BYTES) { "Manifest exceeds byte limit" }
        require(bytes.all { byte ->
            val b = byte.toInt() and 0xff
            b in 0x20..0x7e || b == 0x09 || b == 0x0a || b == 0x0d
        }) { "Manifest must use the defined ASCII JSON subset" }
        val fields = ManifestReader(bytes.toString(Charsets.US_ASCII)).read()
        require(fields.keys == ManifestReader.keys) { "Missing integrity manifest fields" }
        require(fields.getValue("schemaVersion") == SCHEMA_VERSION.toString()) { "Unknown integrity manifest schema" }
        return Manifest(
            SCHEMA_VERSION, fields.getValue("candidateProfileId"),
            fields.getValue("paramSizeBytes").toLongOrNull() ?: throw IllegalArgumentException("Invalid param size"),
            fields.getValue("paramSha256"),
            fields.getValue("binSizeBytes").toLongOrNull() ?: throw IllegalArgumentException("Invalid bin size"),
            fields.getValue("binSha256")
        )
    }

    /**
     * The caller supplies an existing canonical, application-private staging
     * root it exclusively controls (e.g. a future noBackupFilesDir subdir).
     * Creates a fresh isolated child; never uses paths from the manifest or
     * replaces any existing pair. Each stream is opened exactly once and
     * closed here, only when needed. Cancellation is cooperative between
     * reads: a caller/provider must arrange timeout of blocking I/O separately.
     */
    fun stage(
        root: Path,
        manifest: Manifest,
        openParam: () -> InputStream,
        openBin: () -> InputStream,
        checkCancelled: () -> Unit = {}
    ): VerifiedPairBytes {
        checkCancelled()
        val privateRoot = root.toAbsolutePath().normalize()
        require(Files.isDirectory(privateRoot, LinkOption.NOFOLLOW_LINKS) &&
            privateRoot.toRealPath() == privateRoot) { "Invalid private staging root" }
        val total = manifest.paramSizeBytes + manifest.binSizeBytes + MAX_MANIFEST_BYTES
        require(privateRoot.toFile().usableSpace >= total + MIN_FREE_BYTES) { "Insufficient private staging space" }
        val directory = Files.createTempDirectory(privateRoot, "ncnn-candidate-")
        try {
            checkCancelled()
            copyVerified(directory.resolve(PARAM_LEAF), manifest.paramSizeBytes, manifest.paramSha256, openParam, checkCancelled)
            checkCancelled()
            copyVerified(directory.resolve(BIN_LEAF), manifest.binSizeBytes, manifest.binSha256, openBin, checkCancelled)
            checkCancelled()
            val canonical = manifest.canonicalBytes()
            FileChannel.open(directory.resolve(MANIFEST_LEAF), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                writeFully(channel, ByteBuffer.wrap(canonical))
                channel.force(true)
            }
            checkCancelled()
            val actual = Files.newDirectoryStream(directory).use { entries ->
                entries.map { it.fileName.toString() }.toSet()
            }
            check(actual == knownLeaves && knownLeaves.all {
                Files.isRegularFile(directory.resolve(it), LinkOption.NOFOLLOW_LINKS)
            }) { "Incomplete or unexpected candidate staging" }
            verifyStaged(directory.resolve(PARAM_LEAF), manifest.paramSizeBytes, manifest.paramSha256, checkCancelled)
            verifyStaged(directory.resolve(BIN_LEAF), manifest.binSizeBytes, manifest.binSha256, checkCancelled)
            verifyStaged(directory.resolve(MANIFEST_LEAF), canonical.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(canonical).hex(), checkCancelled)
            checkCancelled()
            return StagedPair(manifest, directory)
        } catch (failure: Throwable) {
            // Never return a partially verified pair, even if cleanup fails.
            try { discard(directory) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun copyVerified(
        path: Path, expectedSize: Long, expectedHash: String,
        open: () -> InputStream, checkCancelled: () -> Unit
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        checkCancelled()
        open().use { input ->
            FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                var remaining = expectedSize
                while (remaining > 0L) {
                    checkCancelled()
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val count = input.read(buffer, 0, want)
                    require(count in 1..want) { "Candidate stream shorter than declared or invalid read" }
                    digest.update(buffer, 0, count)
                    writeFully(channel, ByteBuffer.wrap(buffer, 0, count))
                    remaining -= count
                }
                checkCancelled()
                require(input.read() == -1) { "Candidate stream longer than declared" }
                require(digest.digest().hex() == expectedHash) { "Candidate digest mismatch" }
                channel.force(true)
            }
        }
        checkCancelled()
    }

    /** Independent read-back of the exact staged files, not just source-stream hashes. */
    private fun verifyStaged(path: Path, expectedSize: Long, expectedHash: String, checkCancelled: () -> Unit) {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Invalid staged candidate file" }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(64 * 1024)
        // API 26: invoke java.nio.Buffer methods, not JDK 9+ covariant ByteBuffer overrides.
        val cursor: Buffer = buffer
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            require(channel.size() == expectedSize) { "Staged candidate length changed" }
            var remaining = expectedSize
            while (remaining > 0L) {
                checkCancelled()
                cursor.clear()
                cursor.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                val count = channel.read(buffer)
                require(count > 0 && count.toLong() <= remaining) { "Staged candidate read failed" }
                cursor.flip()
                digest.update(buffer)
                remaining -= count
            }
            cursor.clear()
            cursor.limit(1)
            require(channel.read(buffer) == -1 && channel.size() == expectedSize) { "Staged candidate length changed" }
            require(digest.digest().hex() == expectedHash) { "Staged candidate digest mismatch" }
        }
    }

    private fun writeFully(channel: FileChannel, bytes: ByteBuffer) {
        while (bytes.hasRemaining()) check(channel.write(bytes) > 0) { "Candidate staging write stalled" }
    }

    private fun ByteArray.hex(): String = joinToString("") { b ->
        val n = b.toInt() and 0xff
        "0123456789abcdef"[n ushr 4].toString() + "0123456789abcdef"[n and 15]
    }

    /** Delete only known regular leaves of the exact disposable directory. */
    private fun discard(directory: Path) {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Invalid candidate staging directory" }
        val entries = Files.newDirectoryStream(directory).use { it.toList() }
        check(entries.all {
            it.fileName.toString() in knownLeaves && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)
        }) { "Unexpected candidate staging entry; cleanup refused" }
        for (entry in entries) Files.deleteIfExists(entry)
        Files.deleteIfExists(directory)
    }

    private class ManifestReader(private val text: String) {
        private var offset = 0
        private val result = linkedMapOf<String, String>()

        fun read(): Map<String, String> {
            whitespace()
            expect('{')
            whitespace()
            if (peek('}')) { offset++; whitespace(); require(offset == text.length) { "Trailing manifest data" }; return result }
            while (true) {
                whitespace()
                val key = token()
                require(key in keys && !result.containsKey(key)) { "Unknown or duplicate manifest key" }
                whitespace()
                expect(':')
                whitespace()
                result[key] = if (key in integerKeys) integer() else token()
                whitespace()
                if (peek('}')) { offset++; break }
                expect(',')
            }
            whitespace()
            require(offset == text.length) { "Trailing manifest data" }
            return result
        }

        private fun whitespace() {
            while (offset < text.length && text[offset] in " \t\r\n") offset++
        }

        private fun peek(c: Char): Boolean = offset < text.length && text[offset] == c

        private fun expect(c: Char) {
            require(peek(c)) { "Malformed integrity manifest" }
            offset++
        }

        private fun token(): String {
            expect('"')
            val start = offset
            while (offset < text.length && text[offset] != '"') {
                require(text[offset] in 'a'..'z' || text[offset] in 'A'..'Z' ||
                    text[offset] in '0'..'9' || text[offset] in "._-") {
                    "Unsupported manifest string token"
                }
                offset++
            }
            require(offset > start) { "Empty manifest string token" }
            val value = text.substring(start, offset)
            expect('"')
            return value
        }

        private fun integer(): String {
            val start = offset
            while (offset < text.length && text[offset] in '0'..'9') offset++
            require(offset > start && offset - start <= 19) { "Invalid manifest integer" }
            val value = text.substring(start, offset)
            require(value.length == 1 || value[0] != '0') { "Non-canonical manifest integer" }
            return value
        }

        companion object {
            val integerKeys = setOf("schemaVersion", "paramSizeBytes", "binSizeBytes")
            val keys = integerKeys + setOf("candidateProfileId", "paramSha256", "binSha256")
        }
    }
}
