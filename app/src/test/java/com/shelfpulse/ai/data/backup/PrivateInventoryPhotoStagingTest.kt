package com.shelfpulse.ai.data.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateInventoryPhotoStagingTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = byteArrayOf(1, 2, 3, 4, 5)
    private val descriptor = PortablePhoto(5, bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })

    private fun graph(photos: List<PortablePhoto> = listOf(descriptor)): PortableInventorySnapshot {
        val session = PortableSession(5, 1234, "رف", 2, "", "SNAP_AND_VERIFY",
            2, 2, 1, 100L, null, null, null, null, 1, photos.isNotEmpty(), true)
        return PortableInventorySnapshot(1, listOf(session), emptyList(), emptyList(), photos)
    }

    private fun root(base: File) = File(base, PrivateInventoryPhotoStaging.ROOT_NAME)

    private fun expectRejection(block: () -> Unit) {
        try {
            block()
            fail("Invalid staging operation admitted")
        } catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }

    @Test fun exactStagedFileIsUnavailableBeforeSealAndDeletedOnClose() {
        val base = temp.newFolder()
        val outside = File(base, "unrelated.jpg").apply { writeBytes(byteArrayOf(9)) }
        val staging = PrivateInventoryPhotoStaging.create(base)
        try {
            staging.stage(descriptor, bytes)
            expectRejection { staging.openPhoto(5).close() }
            expectRejection { staging.stage(descriptor, bytes) }
            staging.seal(graph())
            assertArrayEquals(bytes, staging.openPhoto(5).use { it.readBytes() })
            expectRejection { staging.stage(descriptor, bytes) }
            assertEquals(1, root(base).listFiles()!!.size)
        } finally {
            staging.close()
        }
        staging.close() // Idempotent cleanup
        assertEquals(0, root(base).listFiles()!!.size)
        assertArrayEquals(byteArrayOf(9), outside.readBytes())
        expectRejection { staging.openPhoto(5).close() }
    }

    @Test fun incompleteAndTamperedStagingCannotBeSealedOrOpened() {
        val base = temp.newFolder()
        PrivateInventoryPhotoStaging.create(base).use { staging ->
            expectRejection { staging.seal(graph()) }
            expectRejection { staging.stage(descriptor, byteArrayOf(0, 0, 0, 0, 0)) }
            staging.stage(descriptor, bytes)
            val file = File(root(base).listFiles()!!.single(), "session_5.jpg")
            file.writeBytes(byteArrayOf(0, 0, 0, 0, 0))
            expectRejection { staging.seal(graph()) }
            file.writeBytes(bytes)
            staging.seal(graph())
            file.writeBytes(byteArrayOf(0, 0, 0, 0, 0))
            expectRejection { staging.openPhoto(5).close() }
        }
        assertEquals(0, root(base).listFiles()!!.size)
    }

    @Test fun anotherOperationAndSymlinkTargetAreNeverDeleted() {
        val base = temp.newFolder()
        val outside = File(base, "keep.jpg").apply { writeBytes(bytes) }
        val a = PrivateInventoryPhotoStaging.create(base)
        val firstDirectory = root(base).listFiles()!!.single()
        val b = PrivateInventoryPhotoStaging.create(base)
        try {
            b.stage(descriptor, bytes)
            Files.createSymbolicLink(File(firstDirectory, "unexpected.jpg").toPath(), outside.toPath())
            expectRejection { a.seal(graph(emptyList())) }
            a.discard()
            assertArrayEquals(bytes, outside.readBytes())
            b.seal(graph())
            assertArrayEquals(bytes, b.openPhoto(5).use { it.readBytes() })
        } finally {
            a.close()
            b.close()
        }
        assertEquals(0, root(base).listFiles()!!.size)
        assertTrue(outside.isFile)
    }

    @Test fun authenticatedImportPreparesRealPrivateFilesAndCorruptedFooterDiscardsThem() {
        val base = temp.newFolder()
        val passphrase = "fixture passphrase for archive".toCharArray()
        val archive = ByteArrayOutputStream().also { out ->
            PortableInventoryArchive.write(out, passphrase, graph(),
                openPhoto = { ByteArrayInputStream(bytes) })
        }.toByteArray()
        PortableInventoryImport.prepareInPrivateRoot(base, ByteArrayInputStream(archive), passphrase).use { prepared ->
            assertEquals(graph().sessions, prepared.snapshot.sessions)
            assertEquals(listOf(descriptor), prepared.snapshot.photos)
            assertArrayEquals(bytes, prepared.openPhoto(5).use { it.readBytes() })
            assertEquals(1, root(base).listFiles()!!.size)
        }
        assertEquals(0, root(base).listFiles()!!.size)
        val broken = archive.copyOf(archive.size - 1)
        expectRejection {
            PortableInventoryImport.prepareInPrivateRoot(base, ByteArrayInputStream(broken), passphrase).close()
        }
        assertEquals(0, root(base).listFiles()!!.size)
    }

    @Test fun failedPrivateDisposalSignalsOwnerBeforeSanitizedFailureReturns() {
        val base = temp.newFolder()
        val passphrase = "fixture passphrase for archive".toCharArray()
        var failureSignals = 0
        var obstruction: File? = null
        // Inject a nonempty child which real staging cleanup must not recurse into.
        // This is confined to the test directory; no user or inventory files touched.
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                val operation = root(base).listFiles()!!.single()
                obstruction = File(operation, "unexpected").apply {
                    check(mkdir())
                    File(this, "keep").writeText("fixture")
                }
                throw java.io.IOException("Synthetic source read failure")
            }
        }
        try {
            expectRejection {
                PortableInventoryImport.prepareInPrivateRoot(base, input, passphrase,
                    onCleanupFailure = { failureSignals++ }, checkCancelled = {}).close()
            }
            assertEquals(1, failureSignals)
            assertTrue(requireNotNull(obstruction).isDirectory)
        } finally {
            passphrase.fill('\u0000')
            obstruction?.deleteRecursively()
            PortableBackupStagingRegistry.reapOrphans(base)
        }
        assertTrue(root(base).listFiles()!!.isEmpty())
    }
}
