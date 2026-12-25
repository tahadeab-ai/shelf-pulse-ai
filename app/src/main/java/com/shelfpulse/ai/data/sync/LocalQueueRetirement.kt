package com.shelfpulse.ai.data.sync

/** A coherent authority snapshot; null proof means no retirement is authorized. */
internal data class SyncQueueRetirementProof(val activeConnectionId: String?)

internal fun queueRetirementProof(
    state: SyncPreferenceState, confirmedDisconnect: Boolean
): SyncQueueRetirementProof? {
    if (state.issue == SyncStorageIssue.UNAVAILABLE && !confirmedDisconnect) return null
    return SyncQueueRetirementProof(state.binding()?.connectionId)
}

/**
 * Snapshot queued connection IDs BEFORE reading configuration. A replacement
 * published afterwards uses a new ID, so it cannot be caught by a retirement
 * of a snapshot ID. The DAO must update only QUEUED rows bound to that exact ID.
 * An unavailable read by itself never retires any request.
 */
internal suspend fun reconcileRetiredQueuedConnections(
    loadQueuedConnectionIds: suspend () -> List<String?>,
    readProof: () -> SyncQueueRetirementProof?,
    holdQueuedConnection: suspend (String?) -> Int
): Boolean {
    val observed = loadQueuedConnectionIds().toSet()
    if (observed.isEmpty()) return true
    val proof = readProof() ?: return false
    val retired = observed.filter { proof.activeConnectionId == null || it != proof.activeConnectionId }.toSet()
    for (id in retired) holdQueuedConnection(id)
    // A revision cap or concurrent delayed old admission may leave work for
    // the next local reconciliation; do not claim completion in that case.
    return loadQueuedConnectionIds().none { it in retired }
}
