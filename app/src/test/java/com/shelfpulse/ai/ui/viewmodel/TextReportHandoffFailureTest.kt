package com.shelfpulse.ai.ui.viewmodel

import com.shelfpulse.ai.data.export.ReportShareCacheFullException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TextReportHandoffFailureTest {
    @Test fun onlyKnownPreDispatchFailureMayReclaimTextReport() {
        val generic = IllegalStateException("synthetic runtime error")
        assertTrue(shouldReclaimTextReportAfterFailure(false, generic))
        assertFalse(shouldReclaimTextReportAfterFailure(true, generic))
        assertTrue(shouldReclaimTextReportAfterFailure(true, SecurityException("known denial")))
        assertFalse(shouldReclaimTextReportAfterFailure(false, CancellationException()))
        assertFalse(shouldReclaimTextReportAfterFailure(true, CancellationException()))
    }

    @Test fun legacyAndCauseAwareBulkCallbacksRetainTheirSemantics() = runBlocking {
        var failureCount = 0
        var capacityCount = 0
        runBulkCsvShare(createReport = { Unit }, launchShare = { throw IllegalStateException() },
            onFailure = { failureCount++ })
        runBulkCsvShare<Unit>(createReport = { throw ReportShareCacheFullException() },
            launchShare = { fail("No report was prepared") }, onFailure = { failureCount++ },
            onCapacityFailure = { capacityCount++ })
        assertEquals(1, failureCount)
        assertEquals(1, capacityCount)

        val ambiguous = IllegalStateException("synthetic ambiguous failure")
        var observed: Exception? = null
        runBulkCsvShareWithFailure(createReport = { Unit }, launchShare = { throw ambiguous },
            onFailure = { observed = it }, onCapacityFailure = { fail("Not a capacity failure") })
        assertSame(ambiguous, observed)

        try {
            runBulkCsvShareWithFailure(createReport = { Unit },
                launchShare = { throw CancellationException("synthetic cancellation") },
                onFailure = { fail("Cancellation is not failure") },
                onCapacityFailure = { fail("Cancellation is not capacity") })
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            // Cancellation bypasses both callbacks.
        }
    }
}
