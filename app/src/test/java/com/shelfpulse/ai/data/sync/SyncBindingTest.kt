package com.shelfpulse.ai.data.sync

import com.shelfpulse.ai.domain.model.InventorySession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SyncBindingTest {
    private fun config(url: String = "https://example.invalid/a", token: String = "synthetic-a") =
        SyncConfig(enabled = true, endpointUrl = url, bearerToken = token, autoSyncOnSave = true)

    private fun row(id: Long, binding: String?) = InventorySession(id = id, shelfLocation = "Synthetic", totalCount = 2,
        syncStatus = "QUEUED", syncConnectionId = binding)

    @Test fun endpointValidationRejectsCleartextDefaultInReleaseAndEmbeddedCredentials() {
        assertTrue(runCatching { checkedSyncUrl("https://example.invalid/a", false) }.isSuccess)
        assertTrue(runCatching { checkedSyncUrl("http://example.invalid/a", false) }.isFailure)
        assertTrue(runCatching { checkedSyncUrl("https://user:password@example.invalid", false) }.isFailure)
        assertTrue(runCatching { checkedSyncUrl("http://127.0.0.1:8080", false) }.isFailure)
        assertTrue(runCatching { checkedSyncUrl("http://localhost:8080", true) }.isSuccess)
        if (!com.shelfpulse.ai.BuildConfig.DEBUG) {
            assertTrue(runCatching { checkedSyncUrl("http://127.0.0.1:8080") }.isFailure)
        }
    }

    @Test fun connectionRotationOnEndpointTokenPresetAndReconnectButNotAutoToggle() {
        val first = config(); val bind = connectionIdForSave(SyncPreferenceState(), first)
        val state = SyncPreferenceState(first, bind)
        assertEquals(bind, connectionIdForSave(state, first.copy(autoSyncOnSave = false)))
        assertNotEquals(bind, connectionIdForSave(state, first.copy(endpointUrl = "https://example.invalid/b")))
        assertNotEquals(bind, connectionIdForSave(state, first.copy(bearerToken = "synthetic-b")))
        assertNotEquals(bind, connectionIdForSave(state, first.copy(preset = ConnectorPreset.INVENTREE_REST)))
        assertNotEquals(bind, connectionIdForSave(SyncPreferenceState(), first))
    }

    @Test fun lateOldAndLegacyRowsNeverUseReplacementConnection() = runBlocking {
        val current = SyncPreferenceState(config("https://example.invalid/new"), "new")
        val rows = listOf(row(1, "old"), row(2, null), row(3, "new"))
        val sent = mutableListOf<Long>(); val finals = mutableMapOf<Long, String>()
        processBoundSync({ current }, { rows }, { _, _ -> true }, { row, status, _ -> finals[row.id] = status; true }) { session, cfg ->
            assertEquals(current.config, cfg); sent.add(session.id); Result.success(Unit)
        }
        assertEquals(listOf(3L), sent)
        assertEquals(mapOf(1L to "HELD", 2L to "HELD", 3L to "SYNCED"), finals)
    }

    @Test fun changedConnectionDuringDurableClaimPreventsAnySend() = runBlocking {
        val old = SyncPreferenceState(config(), "old")
        var state = old; var final = ""
        processBoundSync({ state }, { listOf(row(1, "old")) }, { _, _ ->
            state = SyncPreferenceState(config("https://example.invalid/replaced"), "new"); true
        }, { _, status, _ -> final = status; true }) { _, _ -> error("Stale request reached network") }
        assertEquals("HELD", final)
    }

    @Test fun confirmedDisconnectAndReauthHoldWithoutDispatch() = runBlocking {
        for (state in listOf(SyncPreferenceState(), SyncPreferenceState(issue = SyncStorageIssue.REAUTH_REQUIRED))) {
            var held = false
            val retry = processBoundSync({ state }, { listOf(row(1, "old")) }, { _, _ -> error("No claim") }, { _, status, _ -> held = status == "HELD"; true }) { _, _ -> error("No send") }
            assertTrue(held)
            assertFalse(retry)
        }
    }

    @Test fun unavailableBeforeClaimLeavesAuthorizationQueuedForRetry() = runBlocking {
        val state = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
        val retry = processBoundSync({ state }, { listOf(row(1, "old")) }, { _, _ -> error("No claim") }, { _, _, _ -> error("No mutation") }) { _, _ -> error("No send") }
        assertTrue(retry)
    }

    @Test fun unavailableAfterClaimRestoresOnlyUnsentRevisionThenSameBindingResumes() = runBlocking {
        val original = SyncPreferenceState(config(), "current")
        var state = original
        var queued = row(1, "current").copy(syncRevision = 5)
        var sends = 0
        val retry = processBoundSync({ state }, { listOf(queued) }, { _, _ ->
            state = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
            true
        }, { claimed, status, _ ->
            assertEquals(6L, claimed.syncRevision)
            assertEquals("current", claimed.syncConnectionId)
            assertEquals("QUEUED", status)
            queued = claimed.copy(syncStatus = status, syncRevision = claimed.syncRevision + 1)
            true
        }) { _, _ -> error("No send before secure read succeeds") }
        assertTrue(retry)
        state = original
        assertFalse(processBoundSync({ state }, { listOf(queued) }, { claimed, binding ->
            assertEquals(7L, claimed.syncRevision)
            assertEquals("current", binding.connectionId)
            true
        }, { claimed, status, _ ->
            assertEquals(8L, claimed.syncRevision); assertEquals("SYNCED", status); true
        }) { _, _ -> sends++; Result.success(Unit) })
        assertEquals(1, sends)
    }

    @Test fun failedSendIsUncertainAndNeverAutomaticallyRetried() = runBlocking {
        val state = SyncPreferenceState(config(), "current"); var attempts = 0; var final = ""
        processBoundSync({ state }, { listOf(row(1, "current")) }, { _, _ -> true }, { _, status, _ -> final = status; true }) { _, _ ->
            attempts++; Result.failure(IllegalStateException("Synthetic uncertain delivery"))
        }
        assertEquals(1, attempts); assertEquals("UNCERTAIN", final)
    }

    @Test fun workerClaimsAndFinishesOnlyTheSpecificRevisionAndRecipient() = runBlocking {
        val state = SyncPreferenceState(config(), "current")
        val old = row(1, "old").copy(syncRevision = 4)
        val fresh = row(2, "current").copy(syncRevision = 7)
        val completed = mutableListOf<Pair<Long, Long>>()
        processBoundSync({ state }, { listOf(old, fresh) }, { r, binding ->
            assertEquals(fresh.id, r.id); assertEquals(7L, r.syncRevision); assertEquals("current", binding.connectionId)
            true
        }, { r, _, _ -> completed.add(r.id to r.syncRevision); true }) { r, cfg ->
            assertEquals(fresh.id, r.id)
            assertEquals(state.config, cfg)
            Result.success(Unit)
        }
        assertEquals(listOf(1L to 4L, 2L to 8L), completed)
    }

    @Test fun recipientLabelContainsOnlyOriginPresetAndOpaqueDiscriminator() {
        val state = SyncPreferenceState(config("https://example.invalid/private-route?api_key=secret"), "opaque-connection-a")
        val binding = requireNotNull(state.binding())
        assertTrue(binding.recipientLabel.contains("https://example.invalid"))
        assertFalse(binding.recipientLabel.contains("private-route"))
        assertFalse(binding.recipientLabel.contains("secret"))
        assertFalse(binding.recipientLabel.contains(state.config.bearerToken))
    }
}
