package com.shelfpulse.ai.data.backup

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * One import operation owns one randomly named directory underneath the
 * application's private no-backup area, never under FileProvider exports.
 * No archive path is used. This object has one background I/O owner.
 * Staging is not a committed restore and must be disposed on cancel/failure.
 */
internal class PrivateInventoryPhotoStaging private constructor(
    private val directory: Path
) : PortableInventoryArchive.PhotoStaging, AutoCloseable {
    private val descriptors = linkedMapOf<Long, PortablePhoto>()
    private var totalBytes = 0L
    private var sealed = false
    private var discarding = false

    override fun stage(descriptor: PortablePhoto, bytes: ByteArray) {
        check(!sealed && !discarding) { "Backup staging is no longer writable" }
        require(descriptor.sessionId > 0 && descriptor.sessionId !in descriptors) { "Duplicate or invalid photo" }
        require(descriptor.byteCount in 1..PortableInventorySnapshot.MAX_PHOTO_BYTES &&
            descriptor.byteCount == bytes.size.toLong() &&
            totalBytes + descriptor.byteCount <= PortableInventorySnapshot.MAX_TOTAL_PHOTO_BYTES) {
            "Backup photo exceeds staging limits"
        }
        require(hex(MessageDigest.getInstance("SHA-256").digest(bytes)) == descriptor.sha256) {
            "Backup photo checksum mismatch"
        }
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Missing private backup staging" }
        if (directory.toFile().usableSpace < descriptor.byteCount + MIN_FREE_BYTES) {
            throw IOException("Insufficient private storage for backup")
        }
        // CREATE_NEW refuses a preexisting file, including a symbolic link.
        val path = photoPath(descriptor.sessionId)
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) throw IOException("Could not write staged photo")
            }
            channel.force(true)
        }
        descriptors[descriptor.sessionId] = descriptor
        totalBytes += descriptor.byteCount
    }

    /**
     * Only call after the archive reader has authenticated the footer and EOF.
     * Verify every staged byte from disk and exact descriptor set before any
     * later restore code can receive a stream.
     */
    fun seal(snapshot: PortableInventorySnapshot, checkCancelled: () -> Unit = {}) {
        check(!sealed && !discarding) { "Backup staging is no longer writable" }
        snapshot.validate()
        require(descriptors == snapshot.photos.associateBy { it.sessionId }) { "Incomplete photo staging" }
        val expected = descriptors.keys.map { photoPath(it).fileName }.toSet()
        val actual = Files.newDirectoryStream(directory).use { entries -> entries.map { it.fileName }.toSet() }
        require(actual == expected) { "Unexpected staged photo entries" }
        snapshot.photos.forEach { descriptor ->
            checkCancelled()
            verifiedChannel(descriptor, checkCancelled).close()
        }
        checkCancelled()
        sealed = true
    }

    /**
     * Only a fully sealed operation can supply photo data. Read and verify the
     * same file descriptor, rewound to zero; the caller owns the returned
     * stream and must verify the destination copy again before committing.
     */
    fun openPhoto(sessionId: Long, checkCancelled: () -> Unit = {}): InputStream {
        check(sealed && !discarding) { "Backup staging is not verified" }
        val descriptor = requireNotNull(descriptors[sessionId]) { "Unknown staged photo" }
        return Channels.newInputStream(verifiedChannel(descriptor, checkCancelled))
    }

    private fun verifiedChannel(descriptor: PortablePhoto, checkCancelled: () -> Unit): FileChannel {
        val path = photoPath(descriptor.sessionId)
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Missing or invalid staged photo" }
        val channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        try {
            require(channel.size() == descriptor.byteCount) { "Staged photo length changed" }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(64 * 1024)
            var total = 0L
            while (true) {
                checkCancelled()
                val count = channel.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("Could not read staged photo")
                total += count.toLong()
                require(total <= descriptor.byteCount) { "Staged photo length changed" }
                buffer.flip()
                digest.update(buffer)
                buffer.clear()
            }
            require(total == descriptor.byteCount && hex(digest.digest()) == descriptor.sha256) {
                "Staged photo checksum mismatch"
            }
            channel.position(0L)
            return channel
        } catch (failure: Throwable) {
            try { channel.close() } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun photoPath(sessionId: Long): Path {
        require(sessionId > 0) { "Invalid photo identity" }
        return directory.resolve("session_$sessionId.jpg")
    }

    /**
     * Deletes direct children of this operation only. Never recurse through
     * paths supplied by the archive, other operations, or symbolic links.
     * A cleanup failure is surfaced; retry is permitted but admission stays closed.
     */
    override fun discard() {
        discarding = true
        descriptors.clear()
        totalBytes = 0
        PortableBackupStagingRegistry.release(directory) {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return@release
            check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Invalid private staging directory" }
            Files.newDirectoryStream(directory).use { entries ->
                for (entry in entries) Files.deleteIfExists(entry)
            }
            Files.deleteIfExists(directory)
        }
    }

    override fun close() = discard()

    companion object {
        private const val MIN_FREE_BYTES = 32L * 1024 * 1024
        internal const val ROOT_NAME = "inventory_restore_staging"

        fun create(noBackupDirectory: File): PrivateInventoryPhotoStaging {
            return PrivateInventoryPhotoStaging(
                PortableBackupStagingRegistry.create(noBackupDirectory, PortableBackupStagingRegistry.Kind.RESTORE)
            )
        }

        private fun hex(bytes: ByteArray): String =
            bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}

/** Holds an authenticated graph and its verified, private photo staging. */
internal class PreparedInventoryRestore internal constructor(
    val snapshot: PortableInventorySnapshot,
    private val staging: PrivateInventoryPhotoStaging
) : AutoCloseable {
    @Volatile private var closed = false

    fun requireOpen() {
        check(!closed) { "Prepared inventory has been discarded" }
    }

    fun openPhoto(sessionId: Long, checkCancelled: () -> Unit = {}): InputStream {
        requireOpen()
        return staging.openPhoto(sessionId, checkCancelled)
    }

    override fun close() {
        closed = true
        staging.discard()
    }
}

/** Prepare only; no Room transaction, sync operation or actual restore yet. */
internal object PortableInventoryImport {
    fun prepare(
        context: Context, input: InputStream, passphrase: CharArray, checkCancelled: () -> Unit = {}
    ): PreparedInventoryRestore = prepare(context, input, passphrase, {}, checkCancelled)

    fun prepare(
        context: Context, input: InputStream, passphrase: CharArray,
        onCleanupFailure: () -> Unit, checkCancelled: () -> Unit
    ): PreparedInventoryRestore =
        prepareInPrivateRoot(context.noBackupFilesDir, input, passphrase, onCleanupFailure, checkCancelled)

    internal fun prepareInPrivateRoot(
        noBackupDirectory: File, input: InputStream, passphrase: CharArray, checkCancelled: () -> Unit = {}
    ): PreparedInventoryRestore = prepareInPrivateRoot(noBackupDirectory, input, passphrase, {}, checkCancelled)

    internal fun prepareInPrivateRoot(
        noBackupDirectory: File, input: InputStream, passphrase: CharArray,
        onCleanupFailure: () -> Unit, checkCancelled: () -> Unit
    ): PreparedInventoryRestore {
        checkCancelled()
        val staging = PrivateInventoryPhotoStaging.create(noBackupDirectory)
        try {
            val snapshot = PortableInventoryArchive.read(input, passphrase, staging, checkCancelled)
            staging.seal(snapshot, checkCancelled)
            return PreparedInventoryRestore(snapshot, staging)
        } catch (failure: Throwable) {
            try { staging.discard() } catch (cleanup: Throwable) {
                // Report failure out-of-band before throwing: cancellation can
                // replace the exception at a dispatcher boundary.
                onCleanupFailure()
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
