package com.shelfpulse.ai

import com.shelfpulse.ai.data.csv.CsvExporter
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.storage.ReportTimeZonePreferenceTransaction
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ReportTimeZone
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ReportTimeZoneTest {
    private fun at(value: String) = Instant.parse(value).toEpochMilli()
    private fun formatted(id: String?, instant: String, device: String = "UTC"): String {
        val zone = ReportTimeZone.resolve(id, TimeZone.getTimeZone(device))
        return ReportTimeZone.formatter("yyyy-MM-dd HH:mm:ss Z", Locale.US, zone)
            .format(Date(at(instant)))
    }

    @Test fun followsDeviceAndRejectsInvalidIdentifiers() {
        assertEquals("2026-01-01 03:00:00 +0300", formatted(null, "2026-01-01T00:00:00Z", "Asia/Aden"))
        assertEquals("2025-12-31 19:00:00 -0500", formatted("wrong/zone", "2026-01-01T00:00:00Z", "America/New_York"))
        assertTrue(ReportTimeZone.availableIds.containsAll(listOf("Asia/Aden", "America/New_York", "Asia/Kolkata", "UTC")))
        assertEquals(ReportTimeZone.availableIds.toSet().size, ReportTimeZone.availableIds.size)
    }

    @Test fun customZonesHonorRecordedInstantAndDst() {
        assertEquals("2026-03-08 10:00:00 +0300", formatted("Asia/Aden", "2026-03-08T07:00:00Z"))
        assertEquals("2026-03-08 01:59:59 -0500", formatted("America/New_York", "2026-03-08T06:59:59Z"))
        assertEquals("2026-03-08 03:00:00 -0400", formatted("America/New_York", "2026-03-08T07:00:00Z"))
        assertEquals("2026-03-08 12:30:00 +0530", formatted("Asia/Kolkata", "2026-03-08T07:00:00Z"))
        val ny = ReportTimeZone.resolve("America/New_York")
        assertEquals("GMT-05:00", ReportTimeZone.offsetLabel(ny, at("2026-03-08T06:59:59Z")))
        assertEquals("GMT-04:00", ReportTimeZone.offsetLabel(ny, at("2026-03-08T07:00:00Z")))
        assertEquals("GMT+05:30", ReportTimeZone.offsetLabel(ReportTimeZone.resolve("Asia/Kolkata"), at("2026-03-08T07:00:00Z")))
    }

    @Test fun storageRetainsChoiceAcrossInstancesAndRestoresDeviceOnReset() = runBlocking {
        var raw: String? = null
        val read = { raw }
        val commit: (String?) -> Boolean = { raw = it; true }
        val storage = ReportTimeZonePreferenceTransaction()
        assertNull(storage.read(read))
        assertTrue(storage.save("Asia/Aden", read, commit))
        assertEquals("Asia/Aden", ReportTimeZonePreferenceTransaction().read(read))
        assertFalse(storage.save("invalid", read, commit))
        assertEquals("Asia/Aden", storage.read(read))
        assertTrue(storage.save(null, read, commit))
        assertNull(ReportTimeZonePreferenceTransaction().read(read))
        assertNull(raw)
    }

    @Test fun rejectedSaveRestoresPreviouslyCommittedPreference() = runBlocking {
        var raw: String? = "Asia/Aden"
        val storage = ReportTimeZonePreferenceTransaction()
        val commit: (String?) -> Boolean = { raw = it; it == "Asia/Aden" }
        assertFalse(storage.save("Asia/Kolkata", { raw }, commit))
        assertEquals("Asia/Aden", raw)
        assertEquals("Asia/Aden", storage.read { raw })
    }

    @Test fun observerCreatedDuringCommitReceivesPersistedChoice() = runBlocking {
        var raw: String? = "Asia/Aden"
        val store = ReportTimeZonePreferenceTransaction()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val commit = async(Dispatchers.IO) {
            store.save("Asia/Kolkata", { raw }) { candidate ->
                raw = candidate
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
                true
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val recreated = store.observe { raw }
            assertEquals("Asia/Aden", recreated.value)
            assertEquals("Asia/Aden", store.read { raw })
            proceed.countDown()
            assertTrue(commit.await())
            assertEquals("Asia/Kolkata", recreated.value)
        } finally { proceed.countDown() }
    }

    @Test fun explicitReselectionOfVisibleStaleChoiceWinsAfterPriorCommit() = runBlocking {
        var raw: String? = "Asia/Aden"
        val store = ReportTimeZonePreferenceTransaction()
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val pending = async(Dispatchers.IO) {
            store.save("Asia/Kolkata", { raw }) { candidate ->
                raw = candidate
                entered.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
                true
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val recreated = store.observe { raw }
            val explicitlySelected = recreated.value
            assertEquals("Asia/Aden", explicitlySelected)
            // A tap matching the currently displayed choice must still enter the write queue.
            val reselected = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                store.save(explicitlySelected, { raw }) { raw = it; true }
            }
            assertFalse(reselected.isCompleted)
            proceed.countDown()
            assertTrue(pending.await())
            assertTrue(reselected.await())
            assertEquals("Asia/Aden", raw)
            assertEquals("Asia/Aden", recreated.value)
        } finally { proceed.countDown() }
    }

    @Test fun humanCsvDatesUseChoiceWhileCanonicalJsonRemainsUtc() {
        val epoch = at("2026-03-08T07:00:00Z")
        val session = InventorySession(id = 1, timestamp = epoch, shelfLocation = "Shelf", totalCount = 0)
        val zone = ReportTimeZone.resolve("America/New_York")
        val expected = "2026-03-08 03:00:00 -0400"
        assertTrue(ExportManager.generateCsvString(session, emptyList(), zone).contains(expected))
        assertTrue(ExportManager.generateAllSessionsCsvString(listOf(session), zone).contains(expected))
        assertTrue(CsvExporter.exportSessionToCsvString(session, emptyList(), zone).contains(expected))
        val json = org.json.JSONObject(ExportManager.generateJsonString(session, emptyList())).getJSONObject("session")
        assertEquals(epoch, json.getLong("timestamp"))
        assertEquals("2026-03-08T07:00:00.000Z", json.getString("dateIso"))
    }
}
