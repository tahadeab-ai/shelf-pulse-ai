package com.shelfpulse.ai.data.backup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.security.MessageDigest

class RestoredInventoryPhotoFolderTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = byteArrayOf(1, 2, 3, 4)
    private fun descriptor(id: Long) = PortablePhoto(id, bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })

    @Test fun exclusivePhotoCopyCannotReplaceExistingPhoto() = runBlocking {
        val base = temp.newFolder()
        val folder = RestoredInventoryPhotoFolder.create(base)
        val photo = descriptor(5)
        val path = folder.copy(photo, ByteArrayInputStream(bytes)) {}
        assertArrayEquals(bytes, File(path).readBytes())
        try {
            folder.copy(photo, ByteArrayInputStream(byteArrayOf(9, 9, 9, 9))) {}
            fail("Existing photo was replaced")
        } catch (_: FileAlreadyExistsException) { }
        assertArrayEquals(bytes, File(path).readBytes())
        // An ambiguous commit is not destructive: a live reference preserves it.
        folder.removeUnreferenced { it == path }
        assertTrue(File(path).isFile)
        folder.removeUnreferenced { false }
        assertFalse(File(path).exists())
    }

    @Test fun orphanReconciliationPreservesReferencedAndNormalPhotos() = runBlocking {
        val base = temp.newFolder()
        val normalDirectory = File(base, "session_photos").apply { mkdir() }
        val normal = File(normalDirectory, "session_5.jpg").apply { writeBytes(bytes) }
        val first = RestoredInventoryPhotoFolder.create(base)
        val second = RestoredInventoryPhotoFolder.create(base)
        val committed = first.copy(descriptor(5), ByteArrayInputStream(bytes)) {}
        val orphan = second.copy(descriptor(5), ByteArrayInputStream(bytes)) {}
        assertNotEquals(committed, orphan)
        RestoredInventoryPhotoFolder.reconcile(base) { it == committed }
        assertTrue(File(committed).isFile)
        assertFalse(File(orphan).exists())
        assertArrayEquals(bytes, normal.readBytes())
        RestoredInventoryPhotoFolder.reconcile(base) { false }
        assertFalse(File(committed).exists())
        assertTrue(normal.isFile)
    }

    @Test fun checksumMismatchCannotBeAcceptedAndPartialFileIsReconciled() = runBlocking {
        val base = temp.newFolder()
        val folder = RestoredInventoryPhotoFolder.create(base)
        try {
            folder.copy(descriptor(7), ByteArrayInputStream(byteArrayOf(9, 9, 9, 9))) {}
            fail("Wrong source bytes admitted")
        } catch (_: IllegalArgumentException) { }
        RestoredInventoryPhotoFolder.reconcile(base) { false }
        assertEquals(0, File(base, RestoredInventoryPhotoFolder.ROOT_NAME).listFiles()!!.size)
    }
}
