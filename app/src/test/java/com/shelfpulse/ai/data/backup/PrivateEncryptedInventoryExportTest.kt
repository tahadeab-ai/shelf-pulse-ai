package com.shelfpulse.ai.data.backup

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException

class PrivateEncryptedInventoryExportTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun rows(files: File): CapturedInventoryRows {
        val photoDir = File(files, "session_photos").apply { mkdirs() }
        val photo = File(photoDir, "session_12.jpg").apply { writeBytes(byteArrayOf(1, 3, 5, 7)) }
        val session = PortableSession(12, 42, "رف", 3, "جرد", "SNAP", 4, 3, 1, 7,
            "1234", "ماء", 4, 2.0, 1, true, true)
        return CapturedInventoryRows(listOf(session), emptyList(), emptyList(), mapOf(12L to photo.absolutePath))
    }

    @Test fun preparesOnlyAuthenticatedCiphertextAndCopiesExactBytes() {
        val files = tmp.newFolder("files")
        val privateDir = tmp.newFolder("private")
        val pass = "كلمة مرور للتجربة فقط".toCharArray()
        val captured = rows(files)
        try {
            PrivateEncryptedInventoryExport.prepare(captured, files, privateDir, pass).use { prepared ->
                val root = File(privateDir, PrivateEncryptedInventoryExport.ROOT_NAME)
                val operation = root.listFiles()!!.single()
                val encrypted = operation.listFiles()!!.single()
                assertEquals("inventory.spia", encrypted.name)
                assertEquals(prepared.sizeBytes, encrypted.length())
                val output = ByteArrayOutputStream()
                prepared.copyTo(output)
                assertArrayEquals(encrypted.readBytes(), output.toByteArray())
                var restoredPhoto: ByteArray? = null
                val verified = PortableInventoryArchive.read(ByteArrayInputStream(output.toByteArray()), pass,
                    object : PortableInventoryArchive.PhotoStaging {
                        override fun stage(descriptor: PortablePhoto, bytes: ByteArray) { restoredPhoto = bytes.copyOf() }
                        override fun discard() = Unit
                    })
                assertArrayEquals(byteArrayOf(1, 3, 5, 7), restoredPhoto)
                assertEquals("رف", verified.sessions.single().shelfLocation)
                assertTrue(verified.sessions.single().priorDeliveryPossible)
                // A modified private ciphertext is rejected before writing.
                val changed = encrypted.readBytes().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
                encrypted.writeBytes(changed)
                val rejected = ByteArrayOutputStream()
                assertThrows(IllegalArgumentException::class.java) { prepared.copyTo(rejected) }
                assertEquals(0, rejected.size())
            }
            assertTrue(File(privateDir, PrivateEncryptedInventoryExport.ROOT_NAME).listFiles()!!.isEmpty())
        } finally {
            pass.fill('\u0000')
        }
    }

    @Test fun cancellationDiscardsOnlyItsPrivateStage() {
        val files = tmp.newFolder("files2")
        val privateDir = tmp.newFolder("private2")
        val root = File(privateDir, PrivateEncryptedInventoryExport.ROOT_NAME).apply { mkdir() }
        val unrelated = File(root, "keep").apply { writeText("fixture") }
        val pass = "test-archive-passphrase".toCharArray()
        try {
            assertThrows(CancellationException::class.java) {
                PrivateEncryptedInventoryExport.prepare(rows(files), files, privateDir, pass) {
                    if (root.listFiles()!!.any { it.isDirectory }) throw CancellationException("fixture stop")
                }
            }
            assertEquals(listOf("keep"), root.listFiles()!!.map { it.name })
            assertEquals("fixture", unrelated.readText())
        } finally {
            pass.fill('\u0000')
        }
    }

    @Test fun cancelledPreparationReportsFailedPrivateCleanup() {
        val files = tmp.newFolder("files3")
        val privateDir = tmp.newFolder("private3")
        val root = File(privateDir, PrivateEncryptedInventoryExport.ROOT_NAME)
        var cleanupFailure = false
        val pass = "test-archive-passphrase".toCharArray()
        try {
            val thrown = assertThrows(CancellationException::class.java) {
                PrivateEncryptedInventoryExport.prepare(rows(files), files, privateDir, pass,
                    onCleanupFailure = { cleanupFailure = true }) {
                    root.listFiles()?.singleOrNull()?.let { stage ->
                        File(stage, "unknown-fixture").writeText("must not be deleted")
                        throw CancellationException("fixture stop")
                    }
                }
            }
            assertTrue(cleanupFailure)
            assertTrue(thrown.suppressed.isNotEmpty())
            assertEquals("must not be deleted", File(root.listFiles()!!.single(), "unknown-fixture").readText())
            assertFalse(File(root.listFiles()!!.single(), "inventory.spia").exists())
        } finally { pass.fill('\u0000') }
    }

    @Test fun promptCancellationAfterPreparedHandleReportsCloseFailure() = runTest {
        val files = tmp.newFolder("files4")
        val privateDir = tmp.newFolder("private4")
        val root = File(privateDir, PrivateEncryptedInventoryExport.ROOT_NAME)
        val pass = "test-archive-passphrase".toCharArray()
        val io = StandardTestDispatcher(testScheduler)
        var cleanupFailure = false
        var delivered = false
        try {
            try {
                prepareExportWithHandoff(io, { cleanupFailure = true }) {
                    val handle = PrivateEncryptedInventoryExport.prepare(rows(files), files, privateDir, pass)
                    File(root.listFiles()!!.single(), "unknown-fixture").writeText("keep")
                    currentCoroutineContext().cancel()
                    handle
                }
                delivered = true
            } catch (_: CancellationException) { }
            assertFalse(delivered)
            assertTrue(cleanupFailure)
            assertEquals("keep", File(root.listFiles()!!.single(), "unknown-fixture").readText())
            assertFalse(File(root.listFiles()!!.single(), "inventory.spia").exists())
        } finally { pass.fill('\u0000') }
    }

}
