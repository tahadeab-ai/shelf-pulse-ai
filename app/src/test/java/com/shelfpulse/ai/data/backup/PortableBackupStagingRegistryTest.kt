package com.shelfpulse.ai.data.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PortableBackupStagingRegistryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun startupReaperDeletesOnlyKnownOrphansAndPreservesActiveOperations() {
        val base = temp.newFolder("backup-root")
        val outside = File(base, "real-inventory.jpg").apply { writeBytes(byteArrayOf(9)) }
        val restoreRoot = File(base, PortableBackupStagingRegistry.Kind.RESTORE.rootName).apply { mkdir() }
        val exportRoot = File(base, PortableBackupStagingRegistry.Kind.EXPORT.rootName).apply { mkdir() }
        val orphan = File(restoreRoot, "restore-12345678-1234-1234-1234-123456789abc").apply { mkdir() }
        val oldPhoto = File(orphan, "session_12.jpg").apply { writeBytes(byteArrayOf(1)) }
        val unknown = File(orphan, "other.dat").apply { writeText("fixture") }
        val link = File(orphan, "session_9.jpg")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val oldExport = File(exportRoot, "export-12345678-1234-1234-1234-123456789abc").apply { mkdir() }
        File(oldExport, "inventory.spia").writeBytes(byteArrayOf(2))
        val unrelatedDir = File(restoreRoot, "not-owned").apply { mkdir() }
        val unrelatedPhoto = File(unrelatedDir, "session_3.jpg").apply { writeBytes(byteArrayOf(3)) }
        val activeImport = PrivateInventoryPhotoStaging.create(base)
        val activeExport = PortableBackupStagingRegistry.create(base, PortableBackupStagingRegistry.Kind.EXPORT)
        val activeExportFile = activeExport.resolve("inventory.spia")
        Files.write(activeExportFile, byteArrayOf(4))
        try {
            val activeImportDir = restoreRoot.listFiles()!!.single { it != orphan && it != unrelatedDir }
            val photo = byteArrayOf(5)
            val descriptor = PortablePhoto(6, 1,
                java.security.MessageDigest.getInstance("SHA-256").digest(photo)
                    .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
            activeImport.stage(descriptor, photo)
            assertEquals(3, PortableBackupStagingRegistry.reapOrphans(base))
            assertFalse(oldPhoto.exists())
            assertFalse(oldExport.exists())
            assertEquals("fixture", unknown.readText())
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertArrayEquals(byteArrayOf(9), outside.readBytes())
            assertArrayEquals(byteArrayOf(3), unrelatedPhoto.readBytes())
            assertArrayEquals(photo, File(activeImportDir, "session_6.jpg").readBytes())
            assertArrayEquals(byteArrayOf(4), Files.readAllBytes(activeExportFile))
            assertEquals(0, PortableBackupStagingRegistry.reapOrphans(base))
        } finally {
            activeImport.close()
            PortableBackupStagingRegistry.release(activeExport) {
                Files.deleteIfExists(activeExportFile)
                Files.deleteIfExists(activeExport)
            }
        }
        assertTrue(outside.isFile)
    }

    @Test fun symlinkedStagingRootIsRejectedWithoutTouchingItsTarget() {
        val base = temp.newFolder("another-backup-root")
        val outside = temp.newFolder("outside")
        val content = File(outside, "inventory.spia").apply { writeBytes(byteArrayOf(7)) }
        val root = File(base, PortableBackupStagingRegistry.Kind.EXPORT.rootName)
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            PortableBackupStagingRegistry.reapOrphans(base)
        }
        assertArrayEquals(byteArrayOf(7), content.readBytes())
    }
}
