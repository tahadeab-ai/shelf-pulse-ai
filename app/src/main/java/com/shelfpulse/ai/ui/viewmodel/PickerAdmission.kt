package com.shelfpulse.ai.ui.viewmodel

/** Main-thread, one-shot picker authorization. Survives only with its ViewModel,
 * not a process restart. Returning a URI never grants a new model epoch.
 */
internal class PickerAdmission {
    private data class Ticket(val id: String, val epoch: Long, val generation: Long)
    private var pending: Ticket? = null
    val outstandingId: String? get() = pending?.id

    fun begin(epoch: Long?, generation: Long): Boolean {
        // A changed draft does not complete a physical ActivityResult launch.
        // Do not replace its ticket while an older callback can still arrive.
        if (epoch == null || pending != null) return false
        pending = Ticket(java.util.UUID.randomUUID().toString(), epoch, generation)
        return true
    }

    fun consume(epoch: Long?, generation: Long, expectedId: String? = outstandingId): Long? {
        val ticket = pending ?: return null
        if (ticket.id != expectedId) return null
        pending = null
        return ticket.epoch.takeIf { it == epoch && ticket.generation == generation }
    }

    /** Exact saved-draft cleanup alone must not revoke a picker launched while saving.
     * Keep the original native model epoch; manual tickets instead track the draft generation.
     * Call only after successful compare-and-set of the saved snapshot on Main.
     */
    fun afterSavedDraftCleared(savedGeneration: Long, clearedGeneration: Long, manualOnly: Boolean = false) {
        val ticket = pending ?: return
        if (ticket.generation == savedGeneration && clearedGeneration == savedGeneration + 1) {
            if (!manualOnly || ticket.epoch == savedGeneration) {
                pending = ticket.copy(epoch = if (manualOnly) clearedGeneration else ticket.epoch, generation = clearedGeneration)
            }
        }
    }

    fun cancel(expectedId: String? = outstandingId) {
        if (pending?.id == expectedId) pending = null
    }
}
