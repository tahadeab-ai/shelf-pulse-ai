package com.shelfpulse.ai.nativebridge

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.BuildConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Android filesystem/integrity proof only: no UI, network, model or activation. */
@RunWith(AndroidJUnit4::class)
class NcnnPairIntegrityAndroidFixtureTest {
    private val tag = "ShelfIntegrityQA"
    private val param = "synthetic integrity fixture".toByteArray()
    private val bin = byteArrayOf(3, 5, 7, 11)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private fun manifest() = NcnnPairIntegrityVerifier.Manifest(
        1, NcnnPairIntegrityVerifier.DECLARED_PROFILE,
        param.size.toLong(), sha(param), bin.size.toLong(), sha(bin)
    )
    private fun marker(name: String) { Log.i(tag, "SHELFPULSE_INTEGRITY_ANDROID_$name") }
    private fun children(root: Path) =
        Files.newDirectoryStream(root).use { it.map { child -> child.fileName.toString() }.sorted() }
    private fun assertUnmapped() {
        assertFalse(File("/proc/self/maps").useLines { rows ->
            rows.any { it.contains("lib_shelfpulse_native.so") }
        })
    }

    @Test fun verifyNoBackupIntegrityOnly() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("integrityFixture"))
        assertTrue(BuildConfig.MODEL_FREE)
        val context = instrumentation.targetContext
        assertEquals("com.shelfpulse.ai.emulator", context.packageName)
        assertEquals(35, Build.VERSION.SDK_INT)
        assertTrue(File(context.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
        assertUnmapped()
        marker("BOOTSTRAP_UNMAPPED")
        val root = Files.createTempDirectory(context.noBackupFilesDir.canonicalFile.toPath(), "ncnn-integrity-fixture-")
        val sentinel = root.resolve("existing-model")
        Files.write(sentinel, byteArrayOf(91))
        try {
            val declared = manifest()
            val canonical = declared.canonicalBytes()
            val parsed = NcnnPairIntegrityVerifier.readManifest(ByteArrayInputStream(canonical))
            assertEquals(declared, parsed)
            val staged = NcnnPairIntegrityVerifier.stage(root, parsed,
                { ByteArrayInputStream(param) }, { ByteArrayInputStream(bin) })
            val directory = staged.paramPath.parent
            try {
                assertEquals(root, directory.parent)
                assertArrayEquals(param, Files.readAllBytes(staged.paramPath))
                assertArrayEquals(bin, Files.readAllBytes(staged.binPath))
                assertArrayEquals(canonical, Files.readAllBytes(staged.manifestPath))
                assertEquals(declared, NcnnPairIntegrityVerifier.parseManifest(Files.readAllBytes(staged.manifestPath)))
                assertArrayEquals(byteArrayOf(91), Files.readAllBytes(sentinel))
                assertUnmapped()
                marker("EXACT_PAIR_AND_CANONICAL_RECEIPT")
            } finally {
                staged.close()
            }
            assertTrue(Files.notExists(directory, LinkOption.NOFOLLOW_LINKS))
            assertEquals(listOf("existing-model"), children(root))
            marker("DISPOSAL_VERIFIED")

            var rejected = false
            try {
                NcnnPairIntegrityVerifier.stage(root, parsed,
                    { ByteArrayInputStream(param) }, { ByteArrayInputStream(ByteArray(bin.size)) })
            } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue("Incorrect digest accepted", rejected)
            assertEquals(listOf("existing-model"), children(root))
            marker("DIGEST_REJECTED_AND_CLEANED")

            var changed = false
            var receiptRejected = false
            try {
                NcnnPairIntegrityVerifier.stage(root, parsed,
                    { ByteArrayInputStream(param) }, { ByteArrayInputStream(bin) }, {
                        if (!changed) {
                            val stage = Files.newDirectoryStream(root).use { entries ->
                                entries.singleOrNull { it != sentinel }
                            }
                            val receipt = stage?.resolve("integrity-manifest.json")
                            if (receipt != null && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) {
                                val bad = canonical.copyOf()
                                bad[0] = '['.code.toByte()
                                Files.write(receipt, bad)
                                changed = true
                            }
                        }
                    })
            } catch (_: IllegalArgumentException) { receiptRejected = true }
            assertTrue(changed && receiptRejected)
            assertEquals(listOf("existing-model"), children(root))
            assertArrayEquals(byteArrayOf(91), Files.readAllBytes(sentinel))
            assertUnmapped()
            marker("RECEIPT_TAMPER_REJECTED_AND_CLEANED")
        } finally {
            // Delete only our known sentinel and empty fixture root; fail on unexpected entries.
            Files.deleteIfExists(sentinel)
            Files.delete(root)
        }
        assertTrue(Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
        assertUnmapped()
        marker("COMPLETE_UNMAPPED_AND_ROOT_REMOVED")
    }
}
