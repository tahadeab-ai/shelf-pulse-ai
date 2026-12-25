package com.shelfpulse.ai.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalQueueRetirementTest {
    @Test fun temporaryUnavailableDoesNotAuthorizeRetirementButConfirmedDisconnectDoes() {
        val unavailable = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
        assertNull(queueRetirementProof(unavailable, confirmedDisconnect = false))
        assertEquals(SyncQueueRetirementProof(null), queueRetirementProof(unavailable, confirmedDisconnect = true))
        val active = SyncPreferenceState(SyncConfig(enabled = true, endpointUrl = "https://example.invalid/"), "new")
        assertEquals(SyncQueueRetirementProof("new"), queueRetirementProof(active, confirmedDisconnect = false))
        assertEquals(SyncQueueRetirementProof(null), queueRetirementProof(SyncPreferenceState(), confirmedDisconnect = false))
    }

    @Test fun snapshotBeforeProofProtectsReconnectionAndNeverRetiresTemporaryFailure() = runBlocking {
        val ids = mutableSetOf<String?>("retired", null)
        val held = mutableListOf<String?>()
        assertFalse(reconcileRetiredQueuedConnections({ ids.toList() }, { null }) {
            error("Temporary read failure cannot retire a row")
        })
        assertEquals(setOf("retired", null), ids)
        // A fresh connection is published AFTER the captured snapshot.
        assertTrue(reconcileRetiredQueuedConnections({ ids.toList() }, {
            ids.add("replacement")
            SyncQueueRetirementProof(null)
        }) { id ->
            held.add(id)
            if (ids.remove(id)) 1 else 0
        })
        assertEquals(setOf("retired", null), held.toSet())
        assertEquals(setOf("replacement"), ids)
        assertTrue(reconcileRetiredQueuedConnections({ ids.toList() }, { SyncQueueRetirementProof("replacement") }) {
            error("Never retire the current binding")
        })
    }

    @Test fun incompleteRetirementIsReportedWithoutBlindRetry() = runBlocking {
        var attempts = 0
        assertFalse(reconcileRetiredQueuedConnections({ listOf("retired") }, { SyncQueueRetirementProof(null) }) {
            attempts++
            0
        })
        assertEquals(1, attempts)
    }
}
