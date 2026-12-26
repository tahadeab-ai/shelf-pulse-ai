package com.shelfpulse.ai.data.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Caller holds the process inventory fence and a Room reference transaction. */
internal object OwnedSessionPhotoFiles {
    private val photoName = Regex("session_[1-9][0-9]*\\.jpg")
    private val manualStage = Regex("manual-stage-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg")
    private val restoreOperation = Regex("restore-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    private fun root(filesDir: File): Path {
        val base = filesDir.toPath().toAbsolutePath()
        require(base.normalize() == base && Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            "Invalid private photo root"
        }
        return base
    }

    private fun isPhotoName(name: String): Boolean =
        photoName.matches(name) &&
            name.removePrefix("session_").removeSuffix(".jpg").toLongOrNull() != null

    suspend fun removeIfUnreferenced(filesDir: File, photoPath: String, expectedSessionId: Long? = null, isReferenced: suspend (String) -> Boolean) {
        val base = root(filesDir)
        val path = File(photoPath).toPath()
        if (!path.isAbsolute || path.normalize() != path || path.toString() != photoPath ||
            !path.startsWith(base) || path == base || !isPhotoName(path.fileName.toString())) return
        if (expectedSessionId != null && path.fileName.toString() != "session_${expectedSessionId}.jpg") return
        val relative = base.relativize(path)
        when {
            relative.nameCount == 2 && relative.getName(0).toString() == "session_photos" -> {
                if (!Files.isDirectory(path.parent, LinkOption.NOFOLLOW_LINKS)) return
            }
            relative.nameCount == 3 && relative.getName(0).toString() == "portable_restore_photos" &&
                restoreOperation.matches(relative.getName(1).toString()) -> {
                if (!Files.isDirectory(path.parent.parent, LinkOption.NOFOLLOW_LINKS) ||
                    !Files.isDirectory(path.parent, LinkOption.NOFOLLOW_LINKS)) return
            }
            else -> return
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!isReferenced(photoPath)) Files.deleteIfExists(path)
    }

    suspend fun reconcileNormal(filesDir: File, isSessionPresent: suspend (Long) -> Boolean, isReferenced: suspend (String) -> Boolean) {
        val directory = root(filesDir).resolve("session_photos")
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            "Invalid session photo namespace"
        }
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                // A committed capture row can survive process death between
                // writing its normal photo and attaching photoPath. Keep the
                // only candidate bytes whenever that local identity still exists.
                val name = entry.fileName.toString()
                if (manualStage.matches(name) && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    if (!isReferenced(entry.toAbsolutePath().toString())) Files.deleteIfExists(entry)
                    continue
                }
                if (!isPhotoName(name) || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) continue
                val id = requireNotNull(name.removePrefix("session_").removeSuffix(".jpg").toLongOrNull())
                if (isSessionPresent(id)) continue
                removeIfUnreferenced(filesDir, entry.toAbsolutePath().toString(), id, isReferenced)
            }
        }
    }
}
