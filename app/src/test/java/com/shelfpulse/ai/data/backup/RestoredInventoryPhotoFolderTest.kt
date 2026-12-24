package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.PortablePhotoReferenceBudget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.io.IOException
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

    @Test fun reconciliationDoesNotCreateMissingNamespace() = runBlocking {
        val base = temp.newFolder()
        RestoredInventoryPhotoFolder.reconcile(base) { fail("No photo should need a reference check"); true }
        assertFalse(File(base, RestoredInventoryPhotoFolder.ROOT_NAME).exists())
    }

    @Test fun reconciliationSkipsUnknownPathsAndSymbolicLinks() = runBlocking {
        val base = temp.newFolder()
        val folder = RestoredInventoryPhotoFolder.create(base)
        val orphan = File(folder.copy(descriptor(5), ByteArrayInputStream(bytes)) {})
        val operation = orphan.parentFile!!
        val unknown = File(operation, "session_06.jpg").apply { writeBytes(bytes) }
        val impossibleId = File(operation, "session_9223372036854775808.jpg").apply { writeBytes(bytes) }
        val root = operation.parentFile!!
        val foreignFolder = File(root, "unrecognized").apply { mkdir() }
        val foreignPhoto = File(foreignFolder, "session_7.jpg").apply { writeBytes(bytes) }
        val normalFolder = File(base, "session_photos").apply { mkdir() }
        val normalPhoto = File(normalFolder, "session_8.jpg").apply { writeBytes(bytes) }
        val linkedPhoto = Files.createSymbolicLink(File(operation, "session_8.jpg").toPath(), normalPhoto.toPath())
        val linkedOperation = Files.createSymbolicLink(
            File(root, "restore-12345678-1234-1234-1234-123456789abc").toPath(), normalFolder.toPath()
        )
        val checked = mutableListOf<String>()
        RestoredInventoryPhotoFolder.reconcile(base) { checked += it; false }
        assertEquals(listOf(orphan.absolutePath), checked)
        assertFalse(orphan.exists())
        assertArrayEquals(bytes, unknown.readBytes())
        assertArrayEquals(bytes, impossibleId.readBytes())
        assertArrayEquals(bytes, foreignPhoto.readBytes())
        assertArrayEquals(bytes, normalPhoto.readBytes())
        assertTrue(Files.isSymbolicLink(linkedPhoto))
        assertTrue(Files.isSymbolicLink(linkedOperation))
    }

    @Test fun referenceLookupFailureRetainsUnconfirmedPhoto() = runBlocking {
        val base = temp.newFolder()
        val folder = RestoredInventoryPhotoFolder.create(base)
        val candidate = File(folder.copy(descriptor(9), ByteArrayInputStream(bytes)) {})
        try {
            RestoredInventoryPhotoFolder.reconcile(base) { throw IOException("Reference lookup unavailable") }
            fail("Expected reference lookup failure")
        } catch (_: IOException) { }
        assertArrayEquals(bytes, candidate.readBytes())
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
    private fun referenceBudget(paths: List<String>): PortablePhotoReferenceBudget {
        val sizes = paths.map { it.toByteArray(Charsets.UTF_8).size.toLong() }
        return PortablePhotoReferenceBudget(paths.size.toLong(), sizes.sum(), sizes.maxOrNull() ?: 0L)
    }

    @Test fun oneBoundedSnapshotPreservesDuplicateExactReferencesOnly() = runBlocking {
        val base = temp.newFolder()
        val committed = RestoredInventoryPhotoFolder.create(base)
            .copy(descriptor(5), ByteArrayInputStream(bytes)) {}
        val orphan = RestoredInventoryPhotoFolder.create(base)
            .copy(descriptor(5), ByteArrayInputStream(bytes)) {}
        // A different string is not a DB reference to the canonical path.
        // Duplicate Session references still preserve the committed photo.
        val rows = listOf(committed, committed, orphan.uppercase(java.util.Locale.ROOT))
        var budgetReads = 0
        var pathReads = 0
        val references = readBoundedRestorePhotoReferences(
            { budgetReads++; referenceBudget(rows) },
            { limit ->
                pathReads++
                assertEquals(PortableInventorySnapshot.MAX_SESSIONS + 1, limit)
                rows
            }
        )
        assertEquals(2, references.size)
        assertTrue(committed in references)
        assertFalse(orphan in references)
        RestoredInventoryPhotoFolder.reconcile(base) { it in references }
        assertEquals(1, budgetReads)
        assertEquals(1, pathReads)
        assertArrayEquals(bytes, File(committed).readBytes())
        assertFalse(File(orphan).exists())
    }

    @Test fun oversizedReferencesFailBeforePathAllocationOrPhotoRemoval() = runBlocking {
        val base = temp.newFolder()
        val candidate = File(RestoredInventoryPhotoFolder.create(base)
            .copy(descriptor(9), ByteArrayInputStream(bytes)) {})
        val unsupported = listOf(
            PortablePhotoReferenceBudget(PortableInventorySnapshot.MAX_SESSIONS.toLong() + 1, 100, 100),
            PortablePhotoReferenceBudget(1, PortableCaptureLimits.MAX_PATH_BYTES + 1, 100),
            PortablePhotoReferenceBudget(1, 4097, 4097)
        )
        for (budget in unsupported) {
            var pathReads = 0
            try {
                val references = readBoundedRestorePhotoReferences(
                    { budget }, { pathReads++; emptyList() }
                )
                RestoredInventoryPhotoFolder.reconcile(base) { it in references }
                fail("Oversized reference snapshot admitted")
            } catch (_: IllegalArgumentException) { }
            assertEquals(0, pathReads)
            assertArrayEquals(bytes, candidate.readBytes())
        }
    }

    @Test fun changedReferenceSnapshotNeverReachesDeletionAndLaterReconciliationCanRecover() = runBlocking {
        val base = temp.newFolder()
        val candidate = File(RestoredInventoryPhotoFolder.create(base)
            .copy(descriptor(9), ByteArrayInputStream(bytes)) {})
        val budget = referenceBudget(listOf(candidate.absolutePath))
        val inconsistent = listOf(emptyList(), listOf(candidate.absolutePath + "x"))
        for (rows in inconsistent) {
            try {
                val references = readBoundedRestorePhotoReferences({ budget }, { rows })
                RestoredInventoryPhotoFolder.reconcile(base) { it in references }
                fail("Inconsistent reference snapshot admitted")
            } catch (_: IllegalStateException) { }
            assertArrayEquals(bytes, candidate.readBytes())
        }
        val empty = readBoundedRestorePhotoReferences({ referenceBudget(emptyList()) }, { emptyList() })
        RestoredInventoryPhotoFolder.reconcile(base) { it in empty }
        assertFalse(candidate.exists())
    }

}
