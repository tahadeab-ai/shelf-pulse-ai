package com.shelfpulse.ai.data.backup

import android.content.Context
import androidx.room.withTransaction
import com.shelfpulse.ai.data.db.PortableInventoryDao
import com.shelfpulse.ai.data.db.PortablePhotoReferenceBudget
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.util.UUID

/**
 * Read the exact path references only after SQL preflight. The production
 * caller holds the same Room transaction throughout the snapshot and cleanup.
 * A larger inventory is not a reason to delete anything: reject before
 * materializing paths, or before returning any membership predicate.
 */
internal suspend fun readBoundedRestorePhotoReferences(
    readBudget: suspend () -> PortablePhotoReferenceBudget,
    readPaths: suspend (Int) -> List<String>
): Set<String> {
    val budget = readBudget()
    val maxRows = PortableInventorySnapshot.MAX_SESSIONS
    val maxPathBytes = 4096L
    require(budget.rowCount in 0..maxRows.toLong() &&
        budget.totalBytes in 0..PortableCaptureLimits.MAX_PATH_BYTES &&
        budget.maxPathBytes in 0..maxPathBytes) { "Inventory exceeds restore photo reference limits" }
    val paths = readPaths(maxRows + 1)
    check(paths.size.toLong() == budget.rowCount) { "Photo references changed during cleanup" }
    var total = 0L
    var longest = 0L
    for (path in paths) {
        val bytes = path.toByteArray(Charsets.UTF_8).size.toLong()
        check(bytes <= maxPathBytes) { "Invalid photo reference length" }
        total += bytes
        longest = maxOf(longest, bytes)
    }
    check(total == budget.totalBytes && longest == budget.maxPathBytes) { "Photo reference budget changed during cleanup" }
    // Exact, case-sensitive string membership; duplicate Session references
    // preserve the same file without requiring a count or normalizing paths.
    return paths.toHashSet()
}

/**
 * Restore photos are copied to an isolated final namespace. Normal capture
 * uses session_photos/session_<id>.jpg, so an aborted restore cannot collide
 * with a later capture. History/export read the exact path from Room.
 */
internal class RestoredInventoryPhotoFolder private constructor(private val directory: Path) {
    fun copy(descriptor: PortablePhoto, source: InputStream, checkCancelled: () -> Unit): String {
        require(descriptor.sessionId > 0 && descriptor.byteCount in 1..PortableInventorySnapshot.MAX_PHOTO_BYTES)
        val file = directory.resolve("session_${descriptor.sessionId}.jpg")
        if (directory.toFile().usableSpace < descriptor.byteCount + 32L * 1024 * 1024) {
            throw IOException("Insufficient storage to restore photo")
        }
        FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            verifyAndTransfer(source, descriptor, checkCancelled) { bytes, n ->
                val buffer = ByteBuffer.wrap(bytes, 0, n)
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) <= 0) throw IOException("Could not write restored photo")
                }
            }
            channel.force(true)
        }
        // Hash the destination bytes as well, not just the source stream.
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            Channels.newInputStream(channel).use { input ->
                verifyAndTransfer(input, descriptor, checkCancelled) { _, _ -> }
            }
        }
        return file.toAbsolutePath().toString()
    }

    /**
     * A transaction may have committed even if its caller was cancelled before
     * observing the return value. Reconcile exact references before deleting
     * anything. Only direct, canonical photo names in our own folder qualify.
     */
    suspend fun removeUnreferenced(isReferenced: suspend (String) -> Boolean) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return
        val entries = Files.newDirectoryStream(directory).use { it.toList() }
        for (file in entries) {
            val name = file.fileName.toString()
            if (!PHOTO_NAME.matches(name) || name.removePrefix("session_").removeSuffix(".jpg").toLongOrNull() == null ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue
            if (!isReferenced(file.toAbsolutePath().toString())) Files.deleteIfExists(file)
        }
        if (Files.newDirectoryStream(directory).use { !it.iterator().hasNext() }) {
            Files.deleteIfExists(directory)
        }
    }

    companion object {
        internal const val ROOT_NAME = "portable_restore_photos"
        private val PHOTO_NAME = Regex("session_[1-9][0-9]*\\.jpg")
        private val OPERATION_NAME = Regex("restore-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun create(filesDir: File): RestoredInventoryPhotoFolder {
            val root = rootPath(filesDir)
            Files.createDirectories(root)
            require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Invalid restore photo namespace" }
            return RestoredInventoryPhotoFolder(Files.createDirectory(root.resolve("restore-${UUID.randomUUID()}")))
        }

        // Caller serializes restore and runs the reference checks under a Room
        // transaction. Do not touch normal session photos or unknown paths.
        suspend fun reconcile(filesDir: File, isReferenced: suspend (String) -> Boolean) {
            val root = rootPath(filesDir)
            // Startup is a read/reclaim operation, not a reason to allocate a
            // namespace. Unknown/unreadable roots are not treated as absent.
            if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return
            require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Invalid restore photo namespace" }
            val operations = Files.newDirectoryStream(root).use { it.toList() }
            for (operation in operations) {
                if (OPERATION_NAME.matches(operation.fileName.toString()) &&
                    Files.isDirectory(operation, LinkOption.NOFOLLOW_LINKS)) {
                    RestoredInventoryPhotoFolder(operation).removeUnreferenced(isReferenced)
                }
            }
        }

        // Avoid scanning the inventory on ordinary startup when the restore
        // namespace has never existed. An unknown root remains fail-closed.
        internal fun hasRestoreNamespace(filesDir: File): Boolean =
            !Files.notExists(rootPath(filesDir), LinkOption.NOFOLLOW_LINKS)

        private fun rootPath(filesDir: File): Path {
            val base = filesDir.toPath().toAbsolutePath()
            require(base.normalize() == base && Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
                "Invalid private photo root"
            }
            return base.resolve(ROOT_NAME)
        }

        private fun verifyAndTransfer(
            source: InputStream, descriptor: PortablePhoto, checkCancelled: () -> Unit,
            consume: (ByteArray, Int) -> Unit
        ) {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                checkCancelled()
                val n = source.read(buffer)
                if (n < 0) break
                if (n == 0) throw IOException("Could not read restore photo")
                total += n.toLong()
                require(total <= descriptor.byteCount) { "Restore photo length changed" }
                digest.update(buffer, 0, n)
                consume(buffer, n)
            }
            val hash = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            require(total == descriptor.byteCount && hash == descriptor.sha256) { "Restore photo checksum mismatch" }
        }
    }
}

/**
 * Logical restore into a fresh inventory only. A confirmation is required
 * again at this boundary, after the caller has displayed the verified preview.
 * No sync settings or jobs are restored. No UI wiring or production execution.
 */
internal class RoomPortableInventoryRestore(
    private val database: ShelfPulseDatabase,
    private val filesDir: File
) {
    data class RestoredCounts(val sessions: Int, val records: Int, val catalog: Int, val photos: Int)

    /** Reconcile interrupted final copies without initiating an inventory restore. */
    suspend fun reconcileUnreferencedPhotos() = withContext(Dispatchers.IO) {
        // The same process-wide restore mutex prevents the startup job from
        // touching an in-progress copy. Room excludes concurrent DB writers
        // during exact reference checks. Failure propagates; no blind removal.
        mutex.withLock {
            database.withTransaction {
                val dao = database.portableInventoryDao()
                reconcileRestorePhotos(dao)
            }
        }
    }

    suspend fun restoreConfirmed(prepared: PreparedInventoryRestore, confirmed: Boolean): RestoredCounts =
        withContext(Dispatchers.IO) {
            require(confirmed) { "Restore confirmation is required" }
            mutex.withLock {
                prepared.requireOpen()
                val snapshot = prepared.snapshot
                snapshot.validate()
                val context = currentCoroutineContext()
                val checkCancelled = { context.ensureActive() }
                var folder: RestoredInventoryPhotoFolder? = null
                val dao = database.portableInventoryDao()
                try {
                    // Reclaim only unreferenced restore-owned files. Never
                    // remove a normal photo or an existing inventory row.
                    database.withTransaction {
                        reconcileRestorePhotos(dao)
                        requireFreshInventory()
                    }
                    // Recheck in the actual write transaction. Room allocates
                    // AUTOINCREMENT IDs rather than reviving deleted local IDs
                    // from an archive. Keep the map private until commit.
                    val localIds = linkedMapOf<Long, Long>()
                    database.withTransaction {
                        requireFreshInventory()
                        snapshot.sessions.forEach { session ->
                            checkCancelled()
                            val localId = dao.insertRestoreSession(session.freshRestoreInsert())
                            check(localId > 0 && localIds.put(session.id, localId) == null)
                            session.restoredUncertainty(localId)?.let { dao.insertRestoreUncertainty(it) }
                        }
                        if (snapshot.photos.isNotEmpty()) {
                            val operation = RestoredInventoryPhotoFolder.create(filesDir)
                            folder = operation
                            snapshot.photos.forEach { photo ->
                                checkCancelled()
                                val localId = requireNotNull(localIds[photo.sessionId])
                                // Read the authenticated archive by old key,
                                // but name the private destination by local ID.
                                prepared.openPhoto(photo.sessionId, checkCancelled).use { source ->
                                    val path = operation.copy(photo.copy(sessionId = localId), source, checkCancelled)
                                    check(dao.attachRestorePhoto(localId, path) == 1)
                                }
                            }
                        }
                        snapshot.records.chunked(256).forEach { batch ->
                            checkCancelled()
                            dao.insertRestoreRecords(batch.map { record ->
                                record.freshRestoreInsert(requireNotNull(localIds[record.sessionId]))
                            })
                        }
                        snapshot.catalog.chunked(256).forEach { batch ->
                            checkCancelled()
                            dao.insertRestoreCatalog(batch)
                        }
                        checkCancelled()
                    }
                    RestoredCounts(snapshot.sessions.size, snapshot.records.size, snapshot.catalog.size, snapshot.photos.size)
                } catch (failure: Throwable) {
                    // Even on cancellation, delete newly created files only
                    // when a fresh DB transaction proves they are unreferenced.
                    // If DB access fails, retain them for later reconciliation.
                    val operation = folder
                    if (operation != null) {
                        try {
                            withContext(NonCancellable) {
                                database.withTransaction {
                                    val references = readBoundedRestorePhotoReferences(
                                        dao::photoReferenceBudget, dao::photoReferencePaths
                                    )
                                    operation.removeUnreferenced { it in references }
                                }
                            }
                        } catch (cleanup: Throwable) {
                            if (cleanup !== failure) failure.addSuppressed(cleanup)
                        }
                    }
                    throw failure
                }
            }
        }

    // Caller owns the existing Room transaction and restore mutex. No
    // filesystem entry is removed before a complete bounded reference set.
    private suspend fun reconcileRestorePhotos(dao: PortableInventoryDao) {
        if (!RestoredInventoryPhotoFolder.hasRestoreNamespace(filesDir)) return
        val references = readBoundedRestorePhotoReferences(
            dao::photoReferenceBudget, dao::photoReferencePaths
        )
        RestoredInventoryPhotoFolder.reconcile(filesDir) { it in references }
    }

    private suspend fun requireFreshInventory() {
        val dao = database.portableInventoryDao()
        check(dao.countRestoreSessions() == 0L && dao.countRestoreRecords() == 0L &&
            dao.countRestoreUncertainties() == 0L && dao.countRestoreSettlements() == 0L && dao.countRestoreCatalog() == 0L) {
            "Restore requires an empty inventory and catalog"
        }
    }

    companion object {
        // The app uses one Room instance and process; serializes restore and
        // restore-owned cleanup. Other writers are checked in the transaction.
        private val mutex = Mutex()

        fun forContext(context: Context): RoomPortableInventoryRestore =
            RoomPortableInventoryRestore(ShelfPulseDatabase.getInstance(context), context.filesDir)
    }
}
