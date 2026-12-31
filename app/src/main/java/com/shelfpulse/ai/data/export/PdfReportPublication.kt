package com.shelfpulse.ai.data.export

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Own a new same-directory temporary file; never open the prior report for writing.
 * A failed write, sync, close or atomic move cannot publish a partial report. */
internal object PdfReportPublication {
    fun publish(target: File, write: (FileOutputStream) -> Unit) = publish(
        target, write, { it.fd.sync() }, { from, to ->
            // Do not fall back to delete/copy or a non-atomic rename.
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    )

    internal fun publish(
        target: File,
        write: (FileOutputStream) -> Unit,
        sync: (FileOutputStream) -> Unit,
        atomicMove: (Path, Path) -> Unit
    ) {
        val destination = target.toPath()
        val parent = requireNotNull(destination.parent)
        val temporary = Files.createTempFile(parent, ".shelfpulse-pdf-", ".tmp")
        var published = false
        try {
            FileOutputStream(temporary.toFile()).use { stream ->
                write(stream)
                sync(stream)
            }
            // use has closed the stream successfully before visibility changes.
            atomicMove(temporary, destination)
            published = true
        } finally {
            if (!published) Files.deleteIfExists(temporary)
        }
    }
}
