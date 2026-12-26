package com.shelfpulse.ai.data.export

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnnotatedShareCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_700_000_000_000L
    private val ttl = AnnotatedShareCache.TTL_MS

    private fun cache() = temporary.newFolder("cache")
    private fun exportDir(cache: File) = File(cache, "exports").apply { mkdirs() }
    private fun file(dir: File, name: String, bytes: ByteArray, modified: Long): File =
        File(dir, name).apply {
            writeBytes(bytes)
            Files.setLastModifiedTime(toPath(), FileTime.fromMillis(modified))
        }

    private fun export(cache: File, bytes: ByteArray, policy: AnnotatedShareCache.Policy) =
        AnnotatedShareCache.create(cache, 7L, nowMs = now, policy = policy,
            encode = { it.write(bytes) }, publish = { it })

    @Test fun onlyExpiredRecognizedRegularDerivativesArePruned() {
        val cache = cache()
        val root = exportDir(cache)
        val sourcePhoto = file(cache, "session_7.jpg", byteArrayOf(1), now - ttl * 2)
        val expired = file(root, "shelfpulse_session_7_proof_1234.jpg", byteArrayOf(2), now - ttl)
        val expiredUuid = file(root, "shelfpulse_session_7_proof_01234567-9abc-4def-8123-0123456789ab.jpg",
            byteArrayOf(3), now - ttl - 1)
        val young = file(root, "shelfpulse_session_7_proof_2345.jpg", byteArrayOf(4), now - ttl + 1)
        val future = file(root, "shelfpulse_session_7_proof_3456.jpg", byteArrayOf(5), now + ttl)
        val csv = file(root, "shelfpulse_session_7_proof_1234.csv", byteArrayOf(6), now - ttl * 2)
        val pdf = file(root, "shelfpulse_session_7_report.pdf", byteArrayOf(7), now - ttl * 2)
        val unknown = file(root, "shelfpulse_session_7_proof_user.jpg", byteArrayOf(8), now - ttl * 2)
        val matchingDirectory = File(root, "shelfpulse_session_7_proof_4567.jpg").apply { mkdir() }
        val link = File(root, "shelfpulse_session_7_proof_5678.jpg")
        Files.createSymbolicLink(link.toPath(), sourcePhoto.toPath())

        AnnotatedShareCache.pruneExpired(cache, now)

        assertFalse(expired.exists())
        assertFalse(expiredUuid.exists())
        listOf(sourcePhoto, young, future, csv, pdf, unknown).forEach { assertTrue(it.exists()) }
        assertTrue(matchingDirectory.isDirectory)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertArrayEquals(byteArrayOf(1), sourcePhoto.readBytes())
    }

    @Test fun byteLimitIsEnforcedDuringEncodingWithoutEvictingYoungerShares() {
        val cache = cache()
        val policy = AnnotatedShareCache.Policy(ttlMs = ttl, maxBytes = 10, maxFiles = 5)
        val first = export(cache, ByteArray(6) { 1 }, policy)
        val tooLarge = ByteArray(5) { 2 }
        assertThrows(AnnotatedShareCacheFullException::class.java) { export(cache, tooLarge, policy) }
        assertArrayEquals(ByteArray(6) { 1 }, first.value.readBytes())
        assertEquals(1, exportDir(cache).listFiles()!!.size)
        // Native encoders may report failure rather than propagate an IO exception.
        assertThrows(AnnotatedShareCacheFullException::class.java) {
            AnnotatedShareCache.create(cache, 7L, nowMs = now, policy = policy,
                encode = { out ->
                    out.write(1)
                    runCatching { out.write(ByteArray(4)) }
                }, publish = { fail("Limit failure was published"); it })
        }
        assertEquals(1, exportDir(cache).listFiles()!!.size)

        // The remaining byte budget is usable exactly, but never surpassed.
        val second = export(cache, ByteArray(4) { 3 }, policy)
        assertEquals(10L, first.value.length() + second.value.length())
        assertThrows(AnnotatedShareCacheFullException::class.java) { export(cache, byteArrayOf(4), policy) }
        assertArrayEquals(ByteArray(4) { 3 }, second.value.readBytes())
        assertEquals(2, exportDir(cache).listFiles()!!.size)
    }

    @Test fun countLimitRejectsYoungSharesButNextExportReapsExpiredOne() {
        val cache = cache()
        val policy = AnnotatedShareCache.Policy(ttlMs = ttl, maxBytes = 100, maxFiles = 1)
        val first = export(cache, byteArrayOf(1, 2), policy)
        assertThrows(AnnotatedShareCacheFullException::class.java) { export(cache, byteArrayOf(3), policy) }
        assertArrayEquals(byteArrayOf(1, 2), first.value.readBytes())
        Files.setLastModifiedTime(first.value.toPath(), FileTime.fromMillis(now - ttl))
        val second = export(cache, byteArrayOf(3), policy)
        assertFalse(first.value.exists())
        assertArrayEquals(byteArrayOf(3), second.value.readBytes())
        assertEquals(1, exportDir(cache).listFiles()!!.size)
    }

    @Test fun concurrentExportsOwnSeparateImmutableNamesAndFailureReclaimsOnlyItsOwnCopy() {
        val cache = cache()
        val policy = AnnotatedShareCache.Policy(maxBytes = 100, maxFiles = 4)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val one = executor.submit<AnnotatedShareCache.Owned<File>> {
                assertTrue(start.await(5, TimeUnit.SECONDS))
                export(cache, byteArrayOf(1, 2), policy)
            }
            val two = executor.submit<AnnotatedShareCache.Owned<File>> {
                assertTrue(start.await(5, TimeUnit.SECONDS))
                export(cache, byteArrayOf(3, 4), policy)
            }
            start.countDown()
            val a = one.get(5, TimeUnit.SECONDS)
            val b = two.get(5, TimeUnit.SECONDS)
            assertNotEquals(a.value, b.value)
            assertArrayEquals(byteArrayOf(1, 2), a.value.readBytes())
            assertArrayEquals(byteArrayOf(3, 4), b.value.readBytes())

            // Simulate the caller's definite chooser-launch failure for a.
            a.reclaimAfterLaunchFailure()
            a.reclaimAfterLaunchFailure()
            assertFalse(a.value.exists())
            assertArrayEquals(byteArrayOf(3, 4), b.value.readBytes())
            assertEquals(1, exportDir(cache).listFiles()!!.size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun partialEncodingAndPublicationFailureLeaveOtherShareIntact() {
        val cache = cache()
        val policy = AnnotatedShareCache.Policy(maxBytes = 100, maxFiles = 4)
        val existing = export(cache, byteArrayOf(9), policy)
        assertThrows(IOException::class.java) {
            AnnotatedShareCache.create(cache, 7L, nowMs = now, policy = policy,
                encode = { it.write(byteArrayOf(1)); throw IOException("encoding fixture") },
                publish = { it })
        }
        assertThrows(IOException::class.java) {
            AnnotatedShareCache.create(cache, 7L, nowMs = now, policy = policy,
                encode = { it.write(byteArrayOf(2)) },
                publish = { throw IOException("URI fixture") })
        }
        assertThrows(IOException::class.java) {
            AnnotatedShareCache.create(cache, 7L, nowMs = now, policy = policy,
                encode = {}, publish = { it })
        }
        assertArrayEquals(byteArrayOf(9), existing.value.readBytes())
        assertEquals(listOf(existing.value), exportDir(cache).listFiles()!!.toList())
    }

    @Test fun symlinkExportRootIsRejectedAndReclaimNeverFollowsReplacementLink() {
        val cache = cache()
        val outside = temporary.newFolder("outside")
        val original = file(outside, "shelfpulse_session_7_proof_42.jpg", byteArrayOf(9), now - ttl * 2)
        val exports = File(cache, "exports")
        Files.createSymbolicLink(exports.toPath(), outside.toPath())
        val policy = AnnotatedShareCache.Policy(maxBytes = 100, maxFiles = 4)
        assertThrows(IOException::class.java) { AnnotatedShareCache.pruneExpired(cache, now, policy) }
        assertThrows(IOException::class.java) { export(cache, byteArrayOf(1), policy) }
        assertArrayEquals(byteArrayOf(9), original.readBytes())

        Files.delete(exports.toPath())
        val share = export(cache, byteArrayOf(1), policy)
        Files.delete(share.value.toPath())
        Files.createSymbolicLink(share.value.toPath(), original.toPath())
        share.reclaimAfterLaunchFailure()
        assertTrue(Files.isSymbolicLink(share.value.toPath()))
        assertArrayEquals(byteArrayOf(9), original.readBytes())
    }
}
