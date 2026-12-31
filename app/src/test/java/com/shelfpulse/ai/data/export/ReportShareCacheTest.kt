package com.shelfpulse.ai.data.export

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime

class ReportShareCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_700_000_000_000L
    private val ttl = AnnotatedShareCache.TTL_MS
    private fun share(cache: File, format: AnnotatedShareCache.ReportFormat, bytes: ByteArray,
        policy: AnnotatedShareCache.Policy = AnnotatedShareCache.Policy()) =
        AnnotatedShareCache.createReport(cache, format,
            if (format == AnnotatedShareCache.ReportFormat.STORE_CSV) null else 7L,
            timestamp = 1234L, nowMs = now, policy = policy,
            encode = { it.write(bytes) }, publish = { it })

    @Test fun sameSessionAndTimestampAndBulkClockNeverReplaceEarlierReport() {
        val cache = temporary.newFolder()
        for (format in AnnotatedShareCache.ReportFormat.entries) {
            val first = share(cache, format, byteArrayOf(1))
            val second = share(cache, format, byteArrayOf(2))
            assertNotEquals(first.value, second.value)
            assertArrayEquals(byteArrayOf(1), first.value.readBytes())
            assertArrayEquals(byteArrayOf(2), second.value.readBytes())
            first.reclaimAfterLaunchFailure()
            first.reclaimAfterLaunchFailure()
            assertFalse(first.value.exists())
            assertArrayEquals(byteArrayOf(2), second.value.readBytes())
        }
    }

    @Test fun reportBudgetIsIndependentAndFailureDoesNotEvictEarlierShares() {
        val cache = temporary.newFolder()
        val policy = AnnotatedShareCache.Policy(maxBytes = 4, maxFiles = 2)
        val jpeg = AnnotatedShareCache.create(cache, 7, now, policy, encode = { it.write(ByteArray(4) { 9 }) }, publish = { it })
        val report = share(cache, AnnotatedShareCache.ReportFormat.SESSION_CSV, byteArrayOf(1, 2, 3), policy)
        assertThrows(ReportShareCacheFullException::class.java) {
            share(cache, AnnotatedShareCache.ReportFormat.SESSION_JSON, byteArrayOf(4, 5), policy)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), report.value.readBytes())
        assertArrayEquals(ByteArray(4) { 9 }, jpeg.value.readBytes())
        val exact = share(cache, AnnotatedShareCache.ReportFormat.STORE_CSV, byteArrayOf(4), policy)
        assertThrows(ReportShareCacheFullException::class.java) {
            share(cache, AnnotatedShareCache.ReportFormat.SESSION_CSV, byteArrayOf(5), policy)
        }
        assertEquals(3, File(cache, "exports").listFiles()!!.size)
        Files.setLastModifiedTime(report.value.toPath(), FileTime.fromMillis(now - ttl))
        val next = share(cache, AnnotatedShareCache.ReportFormat.SESSION_JSON, byteArrayOf(5), policy)
        assertFalse(report.value.exists())
        assertArrayEquals(byteArrayOf(4), exact.value.readBytes())
        assertArrayEquals(byteArrayOf(5), next.value.readBytes())
        assertArrayEquals(ByteArray(4) { 9 }, jpeg.value.readBytes())
    }

    @Test fun failureAndExpiryTouchOnlyExactReportFamilyAndOwnedFiles() {
        val cache = temporary.newFolder()
        val policy = AnnotatedShareCache.Policy(maxBytes = 100, maxFiles = 8)
        val retained = share(cache, AnnotatedShareCache.ReportFormat.SESSION_CSV, byteArrayOf(8), policy)
        val expired = share(cache, AnnotatedShareCache.ReportFormat.SESSION_JSON, byteArrayOf(7), policy)
        Files.setLastModifiedTime(expired.value.toPath(), FileTime.fromMillis(now - ttl))
        val root = File(cache, "exports")
        val jpeg = File(root, "shelfpulse_session_7_proof_1234.jpg").apply { writeBytes(byteArrayOf(6)) }
        val pdf = File(root, "shelfpulse_session_7_report.pdf").apply { writeBytes(byteArrayOf(5)) }
        val legacy = File(root, "shelfpulse_session_7_1234.csv").apply { writeBytes(byteArrayOf(4)) }
        val unknown = File(root, "shelfpulse_store_summary_share_user.csv").apply { writeBytes(byteArrayOf(3)) }
        val external = File(cache, "source.txt").apply { writeBytes(byteArrayOf(2)) }
        val link = File(root, "shelfpulse_session_7_1234_share_01234567-9abc-4def-8123-0123456789ab.csv")
        Files.createSymbolicLink(link.toPath(), external.toPath())
        listOf(jpeg, pdf, legacy, unknown, external).forEach {
            Files.setLastModifiedTime(it.toPath(), FileTime.fromMillis(now - ttl * 2))
        }
        AnnotatedShareCache.pruneExpiredReports(cache, now, policy)
        assertFalse(expired.value.exists())
        listOf(retained.value, jpeg, pdf, legacy, unknown, external).forEach { assertTrue(it.exists()) }
        assertTrue(Files.isSymbolicLink(link.toPath()))

        val before = root.list()!!.toSet()
        assertThrows(IOException::class.java) {
            AnnotatedShareCache.createReport(cache, AnnotatedShareCache.ReportFormat.SESSION_CSV, 7, 1234,
                now, policy, encode = { it.write(1); throw IOException("fixture encode") }, publish = { it })
        }
        assertThrows(IOException::class.java) {
            AnnotatedShareCache.createReport(cache, AnnotatedShareCache.ReportFormat.SESSION_CSV, 7, 1234,
                now, policy, encode = { it.write(1) }, publish = { throw IOException("fixture publication") })
        }
        assertEquals(before, root.list()!!.toSet())
        assertArrayEquals(byteArrayOf(8), retained.value.readBytes())
        assertArrayEquals(byteArrayOf(2), external.readBytes())
    }
}
