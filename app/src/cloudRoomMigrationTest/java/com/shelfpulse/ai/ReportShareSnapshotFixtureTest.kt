package com.shelfpulse.ai

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.export.AnnotatedShareCache
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.storage.ReportTimeZoneStorage
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.ui.viewmodel.reclaimTextReportAfterFailure
import com.shelfpulse.ai.ui.viewmodel.runBulkCsvShareWithFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.util.UUID

/** Actual FileProvider URI and export byte snapshots on a disposable offline
 * model-free emulator. Reports and preferences are synthetic; no chooser,
 * external recipient, network, real inventory, detector, or PDF export. */
@RunWith(AndroidJUnit4::class)
class ReportShareSnapshotFixtureTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun requireFixture() {
        check(BuildConfig.MODEL_FREE && context.packageName == "com.shelfpulse.ai.emulator")
        check(context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null)
        check((context.applicationContext as ShelfPulseApplication).nativeEngine.modelReady.value.not())
        check(File("/proc/self/maps").useLines { lines -> lines.none { it.contains("lib_shelfpulse_native.so") } })
    }

    private fun fixture(block: (Context, SharedPreferences, MutableList<AnnotatedShareCache.Owned<Uri>>) -> Unit) {
        requireFixture()
        val name = "report-share-fixture-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owned = mutableListOf<AnnotatedShareCache.Owned<Uri>>()
        // Same cache root as the real provider, but isolate the timezone
        // preference from the actual application's preference file.
        val wrapper = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        try {
            block(wrapper, prefs, owned)
        } finally {
            // No chooser was opened; these exact temporary files were never handed off.
            owned.forEach { it.reclaimAfterLaunchFailure() }
            check(context.deleteSharedPreferences(name))
        }
    }

    private fun zone(wrapper: Context, prefs: SharedPreferences, id: String) {
        assertTrue(prefs.edit().putString("zone_id", id).commit())
        assertEquals(id, ReportTimeZoneStorage(wrapper).read())
    }

    private fun read(uri: Uri): ByteArray =
        requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun session() = InventorySession(
        id = System.nanoTime(), timestamp = Instant.parse("2026-03-08T07:00:00Z").toEpochMilli(),
        shelfLocation = "رف A", totalCount = 0, mode = MANUAL_SNAP_MODE,
        operatorNotes = "First synthetic notes"
    )

    @Test fun sameSessionDifferentZonePreservesOlderCsvAndCanonicalJsonUriBytes() = fixture { wrapper, prefs, owned ->
        val record = session()
        zone(wrapper, prefs, "Asia/Aden")
        val csv1 = ExportManager.createCsvShare(wrapper, record, emptyList()).also { owned.add(it) }.value
        val json1 = ExportManager.createJsonShare(wrapper, record, emptyList()).also { owned.add(it) }.value
        val oldCsv = read(csv1)
        val oldJson = read(json1)
        assertTrue(oldCsv.toString(Charsets.UTF_8).contains("2026-03-08 10:00:00 +0300"))
        assertTrue(oldCsv.toString(Charsets.UTF_8).startsWith("\uFEFF"))
        assertEquals("2026-03-08T07:00:00.000Z",
            JSONObject(oldJson.toString(Charsets.UTF_8)).getJSONObject("session").getString("dateIso"))

        zone(wrapper, prefs, "America/New_York")
        val csv2 = ExportManager.createCsvShare(wrapper, record, emptyList()).also { owned.add(it) }.value
        // Same synthetic session identity and recorded instant, different
        // contents, to make accidental URI replacement directly observable.
        val revised = record.copy(operatorNotes = "Second synthetic notes")
        val json2 = ExportManager.createJsonShare(wrapper, revised, emptyList()).also { owned.add(it) }.value
        assertNotEquals(csv1, csv2)
        assertNotEquals(json1, json2)
        assertArrayEquals(oldCsv, read(csv1))
        assertArrayEquals(oldJson, read(json1))
        val newCsv = read(csv2)
        val newJson = read(json2)
        assertTrue(newCsv.toString(Charsets.UTF_8).contains("2026-03-08 03:00:00 -0400"))
        assertFalse(oldCsv.contentEquals(newCsv))
        val newSession = JSONObject(newJson.toString(Charsets.UTF_8)).getJSONObject("session")
        assertEquals("2026-03-08T07:00:00.000Z", newSession.getString("dateIso"))
        assertEquals(record.timestamp, newSession.getLong("timestamp"))
        assertEquals("Second synthetic notes", newSession.getString("operatorNotes"))
        assertFalse(oldJson.contentEquals(newJson))
    }

    @Test fun bulkSharesAreIndependentAndDefiniteFailureReclaimsOnlyItsCopy() = fixture { wrapper, prefs, owned ->
        val record = session()
        zone(wrapper, prefs, "Asia/Aden")
        val first = ExportManager.createAllSessionsCsvShare(wrapper, listOf(record)).also { owned.add(it) }
        val firstBytes = read(first.value)
        zone(wrapper, prefs, "America/New_York")
        val second = ExportManager.createAllSessionsCsvShare(wrapper, listOf(record)).also { owned.add(it) }
        val secondBytes = read(second.value)
        assertNotEquals(first.value, second.value)
        assertTrue(firstBytes.toString(Charsets.UTF_8).contains("2026-03-08 10:00:00 +0300"))
        assertTrue(secondBytes.toString(Charsets.UTF_8).contains("2026-03-08 03:00:00 -0400"))
        assertArrayEquals(firstBytes, read(first.value))
        first.reclaimAfterLaunchFailure()
        try {
            read(first.value)
            fail("Reclaimed, never-handed-off report is still readable")
        } catch (_: FileNotFoundException) {
            // Expected: exact owned temporary file was removed.
        }
        assertArrayEquals(secondBytes, read(second.value))
    }
    @Test fun textHandoffFailureReclaimsOnlyDefinitePreDispatchAndRetainsAmbiguousOrCancelled() = fixture { wrapper, prefs, owned ->
        zone(wrapper, prefs, "Asia/Aden")
        val record = session()
        fun assertMissing(uri: Uri) {
            try {
                read(uri)
                fail("Definitely failed, never-dispatched report is still readable")
            } catch (_: FileNotFoundException) {
                // Exact owned file removed.
            }
        }
        // Actual FileProvider content, but no real handoff: exercise the same
        // disposition used by the single-report production chooser.
        for ((attempted, failure) in listOf(
            false to IllegalStateException("local intent construction"),
            true to ActivityNotFoundException("no receiver"),
            true to SecurityException("receiver blocked")
        )) {
            val share = ExportManager.createCsvShare(wrapper, record, emptyList()).also { owned.add(it) }
            reclaimTextReportAfterFailure(share, attempted, failure)
            assertMissing(share.value)
        }
        for ((attempted, failure) in listOf(
            true to IllegalStateException("ambiguous runtime/Binder failure"),
            true to CancellationException("cancelled after dispatch"),
            false to CancellationException("cancelled before dispatch")
        )) {
            val share = ExportManager.createJsonShare(wrapper, record, emptyList()).also { owned.add(it) }
            val before = read(share.value)
            reclaimTextReportAfterFailure(share, attempted, failure)
            assertArrayEquals(before, read(share.value))
        }

        // The exact bulk boundary propagates its failure cause rather than
        // deleting every report whenever a generic launch exception occurs.
        val ambiguous = ExportManager.createAllSessionsCsvShare(wrapper, listOf(record)).also { owned.add(it) }
        val before = read(ambiguous.value)
        val runtime = IllegalStateException("ambiguous bulk dispatch fixture")
        var observed: Exception? = null
        runBlocking {
            runBulkCsvShareWithFailure(
                createReport = { ambiguous },
                launchShare = { throw runtime },
                onFailure = { failure ->
                    observed = failure
                    reclaimTextReportAfterFailure(ambiguous, dispatchAttempted = true, failure = failure)
                },
                onCapacityFailure = { fail("Unexpected capacity failure") }
            )
        }
        assertSame(runtime, observed)
        assertArrayEquals(before, read(ambiguous.value))

        val definite = ExportManager.createAllSessionsCsvShare(wrapper, listOf(record)).also { owned.add(it) }
        runBlocking {
            runBulkCsvShareWithFailure(
                createReport = { definite },
                launchShare = { throw IllegalStateException("local construction fixture") },
                onFailure = { reclaimTextReportAfterFailure(definite, dispatchAttempted = false, failure = it) },
                onCapacityFailure = { fail("Unexpected capacity failure") }
            )
        }
        assertMissing(definite.value)
        assertArrayEquals(before, read(ambiguous.value))

        val cancelled = ExportManager.createAllSessionsCsvShare(wrapper, listOf(record)).also { owned.add(it) }
        val cancelledBytes = read(cancelled.value)
        val cancellation = CancellationException("bulk cancellation fixture")
        try {
            runBlocking {
                runBulkCsvShareWithFailure(
                    createReport = { cancelled },
                    launchShare = { throw cancellation },
                    onFailure = { fail("Cancellation is not a handoff failure") },
                    onCapacityFailure = { fail("Cancellation is not a capacity failure") }
                )
            }
            fail("Cancellation did not propagate")
        } catch (_: CancellationException) {
            // No reclaim on cancellation. The fixture cleans its own files only
            // after the byte assertions, because no external dispatch occurred.
        }
        assertArrayEquals(cancelledBytes, read(cancelled.value))
    }

}
