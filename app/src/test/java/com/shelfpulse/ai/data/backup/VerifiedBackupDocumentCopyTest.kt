package com.shelfpulse.ai.data.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class VerifiedBackupDocumentCopyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun exactReadbackIsMandatory() {
        val bytes = byteArrayOf(1, 3, 5)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        VerifiedBackupDocumentCopy.verify(ByteArrayInputStream(bytes), 3, hash)
        for (bad in listOf(byteArrayOf(1, 3), byteArrayOf(1, 3, 5, 7), byteArrayOf(1, 3, 7))) {
            assertThrows(IllegalArgumentException::class.java) {
                VerifiedBackupDocumentCopy.verify(ByteArrayInputStream(bad), 3, hash)
            }
        }
        assertThrows(CancellationException::class.java) {
            VerifiedBackupDocumentCopy.verify(ByteArrayInputStream(bytes), 3, hash) {
                throw CancellationException("fixture cancel")
            }
        }
    }

    @Test fun outputMustCloseBeforeReadbackAndAProviderMismatchFails() {
        val files = tmp.newFolder("files")
        val privateDir = tmp.newFolder("stage")
        val pass = "fixture backup passphrase".toCharArray()
        try {
            val rows = CapturedInventoryRows(emptyList(), emptyList(), emptyList(), emptyMap())
            PrivateEncryptedInventoryExport.prepare(rows, files, privateDir, pass).use { prepared ->
                var closed = false
                val output = object : ByteArrayOutputStream() {
                    override fun close() { closed = true; super.close() }
                }
                VerifiedBackupDocumentCopy.copy(prepared, { output }, {
                    assertTrue(closed)
                    ByteArrayInputStream(output.toByteArray())
                })
                assertEquals(prepared.sizeBytes, output.size().toLong())
                assertThrows(IllegalArgumentException::class.java) {
                    val different = ByteArrayOutputStream()
                    VerifiedBackupDocumentCopy.copy(prepared, { different }, {
                        ByteArrayInputStream(different.toByteArray().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
                    })
                }
                assertThrows(IOException::class.java) {
                    VerifiedBackupDocumentCopy.copy(prepared, {
                        object : OutputStream() {
                            override fun write(b: Int) { throw IOException("fixture provider write error") }
                        }
                    }, { error("Readback must not happen after write failure") })
                }
                // A new explicitly selected destination may still reuse the
                // verified private ciphertext after a provider failure.
                val retry = ByteArrayOutputStream()
                VerifiedBackupDocumentCopy.copy(prepared, { retry }, { ByteArrayInputStream(retry.toByteArray()) })
                assertArrayEquals(output.toByteArray(), retry.toByteArray())
            }
        } finally {
            pass.fill('\u0000')
        }
    }
}
