package com.shelfpulse.ai.data.backup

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
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Read only exact session-owned photo names beneath the trusted filesDir.
 * Never follow an archive path, arbitrary database path, or symbolic link.
 * Missing or changing source bytes fail the whole backup, not a silent
 * omission. No plaintext copy is needed: the archive writes encrypted frames.
 */
internal class TrustedInventoryPhotoSources(private val filesDir: File) {
    class Source internal constructor(
        val descriptor: PortablePhoto,
        internal val path: Path
    )

    /** Cheap trusted-path/size preflight. No photo payload is read. */
    fun measureBytes(sessionId: Long, rawPath: String): Long =
        checkedSize(attributes(resolve(sessionId, rawPath)).size())

    private fun checkedSize(size: Long): Long {
        require(size > 0L) { "Invalid backup photo size" }
        requireBackupCapacity(BackupCapacityKind.PHOTO_BYTES, size, PortableInventorySnapshot.MAX_PHOTO_BYTES)
        return size
    }

    fun describe(sessionId: Long, rawPath: String, checkCancelled: () -> Unit = {}): Source {
        val path = resolve(sessionId, rawPath)
        val before = attributes(path)
        checkedSize(before.size())
        val checksum = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            hashChannel(channel, before.size(), checkCancelled)
        }
        val after = attributes(path)
        require(before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime() &&
            before.fileKey() == after.fileKey()) { "Photo changed during backup capture" }
        return Source(PortablePhoto(sessionId, before.size(), checksum), path)
    }

    /** Verify and rewind the actual descriptor used by archive.write. */
    fun open(source: Source, checkCancelled: () -> Unit = {}): InputStream {
        val path = resolve(source.descriptor.sessionId, source.path.toString())
        val channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        try {
            require(hashChannel(channel, source.descriptor.byteCount, checkCancelled) == source.descriptor.sha256) {
                "Photo changed during backup"
            }
            channel.position(0L)
            return Channels.newInputStream(channel)
        } catch (failure: Throwable) {
            try { channel.close() } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun resolve(sessionId: Long, rawPath: String): Path {
        require(sessionId > 0) { "Invalid backup photo identity" }
        val base = filesDir.toPath().toAbsolutePath().normalize()
        val path = File(rawPath).toPath()
        require(path.isAbsolute && path == path.normalize() && path.startsWith(base) &&
            Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup photo" }
        val relative = base.relativize(path)
        val expectedName = "session_${sessionId}.jpg"
        val normal = relative.nameCount == 2 && relative.getName(0).toString() == "session_photos"
        val restored = relative.nameCount == 3 &&
            relative.getName(0).toString() == RestoredInventoryPhotoFolder.ROOT_NAME &&
            RESTORE_OPERATION.matches(relative.getName(1).toString())
        require((normal || restored) && relative.fileName.toString() == expectedName) {
            "Photo is not in the private inventory namespace"
        }
        var parent = base
        for (index in 0 until relative.nameCount - 1) {
            parent = parent.resolve(relative.getName(index))
            require(Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup photo directory" }
        }
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Backup photo is missing or invalid" }
        return path
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).also {
            require(it.isRegularFile) { "Backup photo is missing or invalid" }
        }

    private fun hashChannel(channel: FileChannel, expectedBytes: Long, checkCancelled: () -> Unit): String {
        require(expectedBytes in 1..PortableInventorySnapshot.MAX_PHOTO_BYTES &&
            channel.size() == expectedBytes) { "Photo changed during backup" }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(64 * 1024)
        var total = 0L
        while (true) {
            checkCancelled()
            val count = channel.read(buffer)
            if (count < 0) break
            if (count == 0) throw IOException("Could not read private photo")
            total += count.toLong()
            require(total <= expectedBytes) { "Photo changed during backup" }
            buffer.flip()
            digest.update(buffer)
            buffer.clear()
        }
        require(total == expectedBytes && channel.size() == expectedBytes) { "Photo changed during backup" }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    companion object {
        private val RESTORE_OPERATION =
            Regex("restore-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
