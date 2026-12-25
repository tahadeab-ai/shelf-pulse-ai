package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Only an already authenticated encrypted archive can leave private staging. */
internal class PreparedEncryptedInventoryBackup internal constructor(
    private val directory: Path,
    private val file: Path,
    val sizeBytes: Long,
    val sha256: String,
    val sessions: Int,
    val records: Int,
    val catalog: Int,
    val photos: Int
) : AutoCloseable {
    private var closed = false

    /**
     * Caller owns the destination stream and must handle partial SAF writes.
     * Do not present success until the exact ciphertext has been copied.
     */
    fun copyTo(output: OutputStream, checkCancelled: () -> Unit = {}) {
        check(!closed) { "Prepared backup has been discarded" }
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Missing prepared backup" }
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            require(channel.size() == sizeBytes && transfer(channel, null, checkCancelled) == sha256) {
                "Prepared backup changed"
            }
            channel.position(0)
            require(transfer(channel, output, checkCancelled) == sha256) { "Prepared backup changed during copy" }
        }
        checkCancelled()
        output.flush()
    }

    private fun transfer(channel: FileChannel, output: OutputStream?, checkCancelled: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(64 * 1024)
        val buffer = ByteBuffer.wrap(bytes)
        var total = 0L
        while (true) {
            checkCancelled()
            buffer.clear()
            val count = channel.read(buffer)
            if (count < 0) break
            if (count == 0) throw IOException("Could not read prepared backup")
            total += count.toLong()
            require(total <= sizeBytes) { "Prepared backup changed" }
            digest.update(bytes, 0, count)
            output?.write(bytes, 0, count)
        }
        require(total == sizeBytes && channel.size() == sizeBytes) { "Prepared backup changed" }
        return hex(digest.digest())
    }

    override fun close() {
        closed = true
        discardPreparedArchive(directory, file)
    }
}

/** Capture and encrypt in the app-private no-backup area; no external writes. */
internal object PrivateEncryptedInventoryExport {
    internal const val ROOT_NAME = "inventory_export_staging"
    private const val FREE_MARGIN_BYTES = 32L * 1024 * 1024

    internal fun requirePrivateStorage(archiveBytes: Long, usableBytes: Long) {
        require(archiveBytes in 0..Long.MAX_VALUE - FREE_MARGIN_BYTES) { "Invalid backup size" }
        requireBackupCapacity(BackupCapacityKind.PRIVATE_STORAGE_BYTES,
            archiveBytes + FREE_MARGIN_BYTES, usableBytes)
    }

    fun prepare(
        rows: CapturedInventoryRows,
        filesDir: File,
        noBackupDir: File,
        passphrase: CharArray,
        onCleanupFailure: () -> Unit = {},
        checkCancelled: () -> Unit = {}
    ): PreparedEncryptedInventoryBackup {
        checkCancelled()
        require(passphrase.size in 12..256) { "Backup passphrase must be 12–256 characters" }
        val sourceReader = TrustedInventoryPhotoSources(filesDir)
        // Size-check all trusted photos before hashing even one of them.
        // A large invalid inventory otherwise reads up to 2 GiB before denial.
        var measuredPhotoBytes = 0L
        for ((sessionId, path) in rows.sourcePhotos) {
            checkCancelled()
            measuredPhotoBytes += sourceReader.measureBytes(sessionId, path)
            requireBackupCapacity(BackupCapacityKind.TOTAL_PHOTO_BYTES,
                measuredPhotoBytes, PortableInventorySnapshot.MAX_TOTAL_PHOTO_BYTES)
        }
        // This is only a lower bound. Exact encrypted size is checked again
        // after actual hashing, snapshot validation and metadata encoding.
        val minimumBytes = 36L + PortableCaptureLimits.METADATA_HEADER_BYTES +
            measuredPhotoBytes + 16L * (rows.sourcePhotos.size + 2)
        requirePrivateStorage(minimumBytes, noBackupDir.usableSpace)
        val sources = linkedMapOf<Long, TrustedInventoryPhotoSources.Source>()
        var totalPhotoBytes = 0L
        for ((sessionId, path) in rows.sourcePhotos) {
            val source = sourceReader.describe(sessionId, path, checkCancelled)
            totalPhotoBytes += source.descriptor.byteCount
            requireBackupCapacity(BackupCapacityKind.TOTAL_PHOTO_BYTES,
                totalPhotoBytes, PortableInventorySnapshot.MAX_TOTAL_PHOTO_BYTES)
            sources[sessionId] = source
        }
        val snapshot = rows.snapshot(sources.values.map { it.descriptor })
        val encodedMetadata = PortableInventoryMetadataCodec.encode(snapshot)
        val metadataSize = encodedMetadata.size
        val expectedMetadataDigest = try {
            MessageDigest.getInstance("SHA-256").digest(encodedMetadata)
        } finally {
            encodedMetadata.fill(0)
        }
        val expectedBytes = 36L + metadataSize + totalPhotoBytes + 16L * (snapshot.photos.size + 2)
        requirePrivateStorage(expectedBytes, noBackupDir.usableSpace)
        val directory = PortableBackupStagingRegistry.create(noBackupDir, PortableBackupStagingRegistry.Kind.EXPORT)
        val file = directory.resolve("inventory.spia")
        try {
            val writeDigest = MessageDigest.getInstance("SHA-256")
            FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val output = DigestOutputStream(Channels.newOutputStream(channel), writeDigest)
                PortableInventoryArchive.write(
                    output, passphrase, snapshot,
                    { id -> sourceReader.open(checkNotNull(sources[id]), checkCancelled) },
                    checkCancelled
                )
                output.flush()
                channel.force(true)
                require(channel.size() == expectedBytes) { "Backup size changed" }
            }
            val ciphertextHash = hex(writeDigest.digest())
            // Reopen and authenticate the exact ciphertext before the SAF picker
            // ever receives a handle. No plaintext photo is copied to disk here.
            val readDigest = MessageDigest.getInstance("SHA-256")
            FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                DigestInputStream(Channels.newInputStream(channel), readDigest).use { input ->
                    val verified = PortableInventoryArchive.read(
                        input, passphrase, object : PortableInventoryArchive.PhotoStaging {
                            override fun stage(descriptor: PortablePhoto, bytes: ByteArray) = Unit
                            override fun discard() = Unit
                        }, checkCancelled
                    )
                    val metadata = PortableInventoryMetadataCodec.encode(verified)
                    try {
                        require(MessageDigest.getInstance("SHA-256").digest(metadata).contentEquals(expectedMetadataDigest)) {
                            "Backup metadata changed"
                        }
                    } finally {
                        metadata.fill(0)
                    }
                }
            }
            require(hex(readDigest.digest()) == ciphertextHash) { "Backup ciphertext changed" }
            checkCancelled()
            return PreparedEncryptedInventoryBackup(directory, file, expectedBytes, ciphertextHash,
                snapshot.sessions.size, snapshot.records.size, snapshot.catalog.size, snapshot.photos.size)
        } catch (failure: Throwable) {
            try { discardPreparedArchive(directory, file) } catch (cleanup: Throwable) {
                onCleanupFailure()
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}

/** No public provider, file picker, sync operation or actual device access here. */
internal class RoomPortableInventoryExport(
    private val database: ShelfPulseDatabase,
    private val filesDir: File,
    private val noBackupDir: File
) {
    suspend fun prepare(passphrase: CharArray, onCleanupFailure: () -> Unit = {}): PreparedEncryptedInventoryBackup =
        prepareExportWithHandoff(onCleanupFailure = onCleanupFailure) {
            val context = currentCoroutineContext()
            val rows = RoomPortableInventoryCapture(database).captureRows()
            PrivateEncryptedInventoryExport.prepare(rows, filesDir, noBackupDir, passphrase, onCleanupFailure) {
                context.ensureActive()
            }
        }
}

/** Retain a prepared handle across prompt cancellation of the IO handoff. */
internal suspend fun prepareExportWithHandoff(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    onCleanupFailure: () -> Unit,
    prepare: suspend () -> PreparedEncryptedInventoryBackup
): PreparedEncryptedInventoryBackup {
    var prepared: PreparedEncryptedInventoryBackup? = null
    try {
        return withContext(dispatcher) { prepare().also { prepared = it } }
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable + dispatcher) { prepared?.close() }
        } catch (cleanup: Throwable) {
            onCleanupFailure()
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private fun discardPreparedArchive(directory: Path, file: Path) {
    PortableBackupStagingRegistry.release(directory) {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return@release
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup staging" }
        Files.deleteIfExists(file)
        Files.deleteIfExists(directory)
    }
}

private fun hex(bytes: ByteArray): String =
    bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
