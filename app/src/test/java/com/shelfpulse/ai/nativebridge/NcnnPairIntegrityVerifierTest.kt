package com.shelfpulse.ai.nativebridge

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NcnnPairIntegrityVerifierTest {
    @get:Rule val temp = TemporaryFolder()
    // Deliberately not model data: only deterministic integrity fixtures.
    private val param = "synthetic param bytes".toByteArray()
    private val bin = byteArrayOf(1, 3, 5, 7, 9, 11)

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun manifest() = NcnnPairIntegrityVerifier.Manifest(
        1, NcnnPairIntegrityVerifier.DECLARED_PROFILE,
        param.size.toLong(), sha(param), bin.size.toLong(), sha(bin)
    )

    private fun root(): Path = temp.newFolder().toPath().toRealPath()
    private fun children(root: Path): List<String> =
        Files.newDirectoryStream(root).use { entries -> entries.map { it.fileName.toString() }.sorted() }

    private inline fun <reified E : Throwable> rejected(block: () -> Unit) {
        try { block() } catch (failure: Throwable) {
            assertTrue("Expected ${E::class.java.simpleName}, got ${failure.javaClass.simpleName}", failure is E)
            return
        }
        fail("Unexpected integrity admission")
    }

    private fun assertRevoked(staged: NcnnPairIntegrityVerifier.VerifiedPairBytes) {
        rejected<IllegalStateException> { staged.manifest }
        rejected<IllegalStateException> { staged.paramPath }
        rejected<IllegalStateException> { staged.binPath }
        rejected<IllegalStateException> { staged.manifestPath }
    }

    private open class TrackingInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var wasClosed = false
        var bytesRead = 0
        var largestRequest = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            largestRequest = maxOf(largestRequest, len)
            return super.read(b, off, len).also { if (it > 0) bytesRead += it }
        }
        override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }
        override fun close() { wasClosed = true; super.close() }
    }

    @Test fun exactManifestAndPairAreVerifiedInUniqueDisposableDirectory() {
        val root = root()
        val existing = root.resolve("candidate.param")
        Files.write(existing, byteArrayOf(99))
        val p = TrackingInput(param)
        val b = TrackingInput(bin)
        val parsed = NcnnPairIntegrityVerifier.readManifest(ByteArrayInputStream(manifest().canonicalBytes()))
        assertEquals(manifest(), parsed)
        val staged = NcnnPairIntegrityVerifier.stage(root, parsed, { p }, { b })
        val directory = staged.paramPath.parent
        try {
            assertEquals(parsed, staged.manifest)
            assertEquals(root, directory.parent)
            assertTrue(directory.fileName.toString().startsWith("ncnn-candidate-"))
            assertArrayEquals(param, Files.readAllBytes(staged.paramPath))
            assertArrayEquals(bin, Files.readAllBytes(staged.binPath))
            assertEquals(parsed, NcnnPairIntegrityVerifier.parseManifest(Files.readAllBytes(staged.manifestPath)))
            assertTrue(p.wasClosed && b.wasClosed)
            assertArrayEquals(byteArrayOf(99), Files.readAllBytes(existing))
        } finally {
            staged.close()
        }
        assertEquals(listOf("candidate.param"), children(root))
        assertRevoked(staged)
        staged.close() // terminal disposal is idempotent
        assertRevoked(staged)
        assertArrayEquals(byteArrayOf(99), Files.readAllBytes(existing))
    }

    @Test fun strictManifestRejectsDuplicateUnknownAndMalformedFields() {
        val valid = manifest().canonicalBytes().toString(Charsets.US_ASCII).trim()
        val invalid = listOf(
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":01"),
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1e0"),
            valid.replace(NcnnPairIntegrityVerifier.DECLARED_PROFILE, "approved-runtime"),
            valid.replace(sha(param), sha(param).uppercase(java.util.Locale.ROOT)),
            valid.replace("\"paramSizeBytes\":${param.size}", "\"paramSizeBytes\":0"),
            valid.replace("\"paramSizeBytes\":${param.size}", "\"paramSizeBytes\":-1"),
            valid.replace("\"paramSizeBytes\":${param.size}", "\"paramSizeBytes\":1048577"),
            valid.replace("\"binSizeBytes\":${bin.size}", "\"binSizeBytes\":33554433"),
            valid.replace("\"binSizeBytes\":${bin.size}", "\"binSizeBytes\":9999999999999999999"),
            valid.dropLast(1) + ",\"path\":\"../active.bin\"}",
            valid.dropLast(1) + ",}",
            valid + "{}",
            valid.replace(",\"binSha256\":\"${sha(bin)}\"", ""),
            valid.replace("\"candidateProfileId\"", "\"candidate\\u0050rofileId\"")
        )
        for (candidate in invalid) rejected<IllegalArgumentException> {
            NcnnPairIntegrityVerifier.parseManifest(candidate.toByteArray())
        }
        assertEquals(manifest(), NcnnPairIntegrityVerifier.parseManifest((" \t"+valid+"\r\n").toByteArray()))
    }

    @Test fun oversizedManifestReadIsBoundedAndClosed() {
        val input = TrackingInput(ByteArray(NcnnPairIntegrityVerifier.MAX_MANIFEST_BYTES + 100) { 65 })
        rejected<IllegalArgumentException> { NcnnPairIntegrityVerifier.readManifest(input) }
        assertTrue(input.wasClosed)
        assertEquals(NcnnPairIntegrityVerifier.MAX_MANIFEST_BYTES + 1, input.bytesRead)
    }

    @Test fun wrongDigestShortAndOverlongParamNeverOpenBinOrLeaveStaging() {
        val root = root()
        for (bad in listOf(param.copyOf(param.size - 1), param + byteArrayOf(0), ByteArray(param.size))) {
            val p = TrackingInput(bad)
            var binOpened = false
            rejected<IllegalArgumentException> {
                NcnnPairIntegrityVerifier.stage(root, manifest(), { p }, {
                    binOpened = true
                    ByteArrayInputStream(bin)
                })
            }
            assertTrue(p.wasClosed)
            assertFalse(binOpened)
            assertTrue(children(root).isEmpty())
            assertTrue(p.bytesRead <= param.size + 1)
        }
    }

    @Test fun wrongBinDigestRemovesEarlierVerifiedParamAndClosesBothStreams() {
        val root = root()
        val p = TrackingInput(param)
        val b = TrackingInput(ByteArray(bin.size))
        rejected<IllegalArgumentException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(), { p }, { b })
        }
        assertTrue(p.wasClosed && b.wasClosed)
        assertTrue(children(root).isEmpty())
    }

    @Test fun providerFailureDuringSecondFileCleansBothPartialFiles() {
        val root = root()
        val p = TrackingInput(param)
        var closed = false
        val b = object : InputStream() {
            var first = true
            override fun read(): Int = throw IOException("synthetic provider failure")
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (!first) throw IOException("synthetic provider failure")
                first = false
                buffer[offset] = 1
                return 1
            }
            override fun close() { closed = true }
        }
        rejected<IOException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(), { p }, { b })
        }
        assertTrue(p.wasClosed && closed)
        assertTrue(children(root).isEmpty())
    }

    @Test fun cancellationBeforeOpenAndDuringStreamDiscardsOnlyStaging() {
        val root = root()
        val sentinel = root.resolve("existing-model")
        Files.write(sentinel, byteArrayOf(42))
        var opened = false
        rejected<CancellationException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(),
                { opened = true; ByteArrayInputStream(param) },
                { opened = true; ByteArrayInputStream(bin) },
                { throw CancellationException("synthetic stop") })
        }
        assertFalse(opened)
        assertEquals(listOf("existing-model"), children(root))

        var cancelled = false
        var binOpened = false
        val p = object : TrackingInput(param) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, minOf(len, 2))
                cancelled = true
                return count
            }
        }
        rejected<CancellationException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(), { p }, {
                binOpened = true
                ByteArrayInputStream(bin)
            }, { if (cancelled) throw CancellationException("synthetic stop") })
        }
        assertTrue(p.wasClosed)
        assertFalse(binOpened)
        assertEquals(listOf("existing-model"), children(root))
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(sentinel))
    }

    @Test fun stagedReadbackDetectsChangedFirstFileBeforeReturningPair() {
        val root = root()
        rejected<IllegalArgumentException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(), { ByteArrayInputStream(param) }, {
                val directory = Files.newDirectoryStream(root).use { it.single() }
                Files.write(directory.resolve("candidate.param"), ByteArray(param.size))
                ByteArrayInputStream(bin)
            })
        }
        assertTrue(children(root).isEmpty())
    }

    @Test fun stagedManifestReadbackDetectsChangedReceiptBeforeReturningPair() {
        val root = root()
        var tampered = false
        rejected<IllegalArgumentException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(),
                { ByteArrayInputStream(param) }, { ByteArrayInputStream(bin) }, {
                    if (!tampered) {
                        val directory = Files.newDirectoryStream(root).use { it.singleOrNull() }
                        val receipt = directory?.resolve("integrity-manifest.json")
                        if (receipt != null && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) {
                            val canonical = manifest().canonicalBytes()
                            canonical[0] = '['.code.toByte()
                            Files.write(receipt, canonical)
                            tampered = true
                        }
                    }
                })
        }
        assertTrue("Receipt must have been altered before read-back", tampered)
        assertTrue(children(root).isEmpty())
    }

    private fun symlink(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (unsupported: UnsupportedOperationException) {
            assumeNoException("Symbolic links are unsupported by this filesystem", unsupported)
        }
    }

    @Test fun rejectsSymlinkStagingRootBeforeOpeningStreams() {
        val parent = root()
        val actual = Files.createDirectory(parent.resolve("private"))
        val link = parent.resolve("alias")
        symlink(link, actual)
        try {
            rejected<IllegalArgumentException> {
                NcnnPairIntegrityVerifier.stage(link, manifest(),
                    { error("Param must not open") }, { error("Bin must not open") })
            }
            assertTrue(Files.isSymbolicLink(link))
            assertTrue(children(actual).isEmpty())
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test fun knownSymlinkLeafIsNotFollowedOrDeletedDuringFailureCleanup() {
        val root = root()
        val sentinel = root.resolve("existing-model")
        Files.write(sentinel, param)
        val probe = root.resolve("symlink-probe")
        symlink(probe, sentinel)
        Files.delete(probe)
        var directory: Path? = null
        try {
            var failure: Throwable? = null
            try {
                NcnnPairIntegrityVerifier.stage(root, manifest(), { ByteArrayInputStream(param) }, {
                    val stage = Files.newDirectoryStream(root).use { it.single { path -> path != sentinel } }
                    directory = stage
                    val leaf = stage.resolve("candidate.param")
                    Files.delete(leaf)
                    Files.createSymbolicLink(leaf, sentinel)
                    ByteArrayInputStream(bin)
                })
            } catch (caught: Throwable) {
                failure = caught
            }
            assertTrue(failure is IllegalStateException)
            assertTrue("Cleanup refusal must be visible", failure!!.suppressed.any {
                it is IllegalStateException && it.message?.contains("cleanup refused") == true
            })
            val stage = checkNotNull(directory)
            assertTrue(Files.isSymbolicLink(stage.resolve("candidate.param")))
            assertArrayEquals(param, Files.readAllBytes(sentinel))
        } finally {
            directory?.let { stage ->
                Files.deleteIfExists(stage.resolve("candidate.param"))
                Files.deleteIfExists(stage.resolve("candidate.bin"))
                Files.deleteIfExists(stage.resolve("integrity-manifest.json"))
                Files.deleteIfExists(stage)
            }
        }
        assertEquals(listOf("existing-model"), children(root))
    }

    @Test fun failedCloseRevokesHandleAndAllowsOnlyOwnedCleanupRetry() {
        val root = root()
        val sentinel = root.resolve("existing-model")
        Files.write(sentinel, byteArrayOf(91))
        val staged = NcnnPairIntegrityVerifier.stage(root, manifest(),
            { ByteArrayInputStream(param) }, { ByteArrayInputStream(bin) })
        // Capture fixture paths while the verified handle is still open.
        // They are used only to inspect and remove the test obstruction.
        val directory = staged.paramPath.parent
        val extra = directory.resolve("unrelated")
        Files.write(extra, byteArrayOf(44))
        try {
            rejected<IllegalStateException> { staged.close() }
            assertRevoked(staged)
            assertArrayEquals(byteArrayOf(44), Files.readAllBytes(extra))
            assertArrayEquals(param, Files.readAllBytes(directory.resolve("candidate.param")))
            assertArrayEquals(bin, Files.readAllBytes(directory.resolve("candidate.bin")))
            assertArrayEquals(manifest().canonicalBytes(), Files.readAllBytes(directory.resolve("integrity-manifest.json")))

            // A refused cleanup is retryable, but never reopens the handle.
            rejected<IllegalStateException> { staged.close() }
            assertRevoked(staged)
            assertArrayEquals(byteArrayOf(44), Files.readAllBytes(extra))
            assertArrayEquals(byteArrayOf(91), Files.readAllBytes(sentinel))
        } finally {
            Files.deleteIfExists(extra)
            staged.close()
        }
        assertRevoked(staged)
        assertTrue(Files.notExists(directory, LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("existing-model"), children(root))
        assertArrayEquals(byteArrayOf(91), Files.readAllBytes(sentinel))
        staged.close()
        assertRevoked(staged)
    }

    @Test fun zeroProgressProviderReadsFailClosedWithoutLooping() {
        val root = root()
        var closed = false
        val zeroRead = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
            override fun close() { closed = true }
        }
        rejected<IllegalArgumentException> {
            NcnnPairIntegrityVerifier.stage(root, manifest(), { zeroRead }, { error("Bin must not open") })
        }
        assertTrue(closed)
        assertTrue(children(root).isEmpty())
    }

}
