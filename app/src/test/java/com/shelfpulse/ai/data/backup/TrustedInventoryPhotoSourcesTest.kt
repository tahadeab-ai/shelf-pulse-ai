package com.shelfpulse.ai.data.backup

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class TrustedInventoryPhotoSourcesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun acceptsExactNormalAndRestoredPathsAndRejectsChangedBytes() {
        val base = temporaryFolder.newFolder("private")
        val normal = File(base, "session_photos").apply { mkdir() }
        val photo = File(normal, "session_12.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val reader = TrustedInventoryPhotoSources(base)
        val source = reader.describe(12, photo.absolutePath)
        assertEquals(3L, source.descriptor.byteCount)
        assertArrayEquals(byteArrayOf(1, 2, 3), reader.open(source).use { it.readBytes() })
        photo.writeBytes(byteArrayOf(3, 2, 1))
        assertThrows(IllegalArgumentException::class.java) { reader.open(source).close() }
        val restoredDir = File(base, "portable_restore_photos/restore-12345678-1234-1234-1234-123456789abc").apply { mkdirs() }
        val restored = File(restoredDir, "session_12.jpg").apply { writeBytes(byteArrayOf(4, 5)) }
        val restoredSource = reader.describe(12, restored.absolutePath)
        assertArrayEquals(byteArrayOf(4, 5), reader.open(restoredSource).use { it.readBytes() })
        assertThrows(IllegalArgumentException::class.java) { reader.describe(13, restored.absolutePath) }
        restored.delete()
        assertThrows(IllegalArgumentException::class.java) { reader.open(restoredSource).close() }
    }

    @Test fun rejectsArbitraryPathsAndSymlinkComponentsWithoutReadingThem() {
        val base = temporaryFolder.newFolder("private2")
        val outside = temporaryFolder.newFolder("outside")
        val outsidePhoto = File(outside, "session_7.jpg").apply { writeBytes(byteArrayOf(8)) }
        val reader = TrustedInventoryPhotoSources(base)
        assertThrows(IllegalArgumentException::class.java) { reader.describe(7, outsidePhoto.absolutePath) }
        val normal = File(base, "session_photos").apply { mkdir() }
        val symlink = File(normal, "session_7.jpg")
        Files.createSymbolicLink(symlink.toPath(), outsidePhoto.toPath())
        assertThrows(IllegalArgumentException::class.java) { reader.describe(7, symlink.absolutePath) }
        Files.delete(symlink.toPath())
        Files.delete(normal.toPath())
        Files.createSymbolicLink(normal.toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            reader.describe(7, File(normal, "session_7.jpg").absolutePath)
        }
        assertArrayEquals(byteArrayOf(8), outsidePhoto.readBytes())
    }
}
