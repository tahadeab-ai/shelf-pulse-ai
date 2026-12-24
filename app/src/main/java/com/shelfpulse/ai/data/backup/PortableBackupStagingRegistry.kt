package com.shelfpulse.ai.data.backup

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/**
 * Process-local ownership of disposable private archive staging. No database
 * or ordinary inventory photos are ever visited. Startup reclamation and
 * operation creation/close share the same lock so a live import/export cannot
 * be mistaken for an orphan. The app does not use a separate backup process.
 */
internal object PortableBackupStagingRegistry {
    internal enum class Kind(val rootName: String, val prefix: String) {
        RESTORE("inventory_restore_staging", "restore-"),
        EXPORT("inventory_export_staging", "export-")
    }

    private val lock = Any()
    private val active = mutableSetOf<Path>()
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val photo = Regex("session_[1-9][0-9]*\\.jpg")

    fun create(noBackupDirectory: File, kind: Kind): Path = synchronized(lock) {
        val root = root(noBackupDirectory, kind)
        Files.createDirectories(root)
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup root" }
        val operation = Files.createDirectory(root.resolve(kind.prefix + UUID.randomUUID()))
        check(active.add(operation)) { "Duplicate staging operation" }
        operation
    }

    /** Release only after the operation has stopped using its files. */
    fun release(directory: Path, discard: () -> Unit) = synchronized(lock) {
        try {
            discard()
        } finally {
            active.remove(directory)
        }
    }

    /**
     * Only UUID directories created by this version, not arbitrary paths.
     * Delete only known regular generated leaves, never follow symlinks,
     * recurse into directories, delete unknown names, or touch active owners.
     */
    fun reapOrphans(noBackupDirectory: File): Int = synchronized(lock) {
        var removed = 0
        for (kind in Kind.entries) {
            val root = root(noBackupDirectory, kind)
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) continue
            require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup root" }
            Files.newDirectoryStream(root).use { operations ->
                for (operation in operations) {
                    val name = operation.fileName.toString()
                    if (!name.startsWith(kind.prefix) || !uuid.matches(name.removePrefix(kind.prefix)) ||
                        operation in active || !Files.isDirectory(operation, LinkOption.NOFOLLOW_LINKS)) continue
                    Files.newDirectoryStream(operation).use { children ->
                        for (file in children) {
                            val filename = file.fileName.toString()
                            val known = when (kind) {
                                Kind.RESTORE -> photo.matches(filename)
                                Kind.EXPORT -> filename == "inventory.spia"
                            }
                            if (known && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
                                Files.deleteIfExists(file)) removed++
                        }
                    }
                    if (Files.newDirectoryStream(operation).use { !it.iterator().hasNext() }) {
                        if (Files.deleteIfExists(operation)) removed++
                    }
                }
            }
        }
        removed
    }

    private fun root(noBackupDirectory: File, kind: Kind): Path {
        val base = noBackupDirectory.toPath().toAbsolutePath().normalize()
        require(Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) { "Invalid private backup root" }
        return base.resolve(kind.rootName)
    }
}
