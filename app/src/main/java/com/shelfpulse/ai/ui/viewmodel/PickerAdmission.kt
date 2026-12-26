package com.shelfpulse.ai.ui.viewmodel

/** Main-thread, one-shot picker authorization. Survives only with its ViewModel,
 * not a process restart. Returning a URI never grants a new model epoch.
 */
internal class PickerAdmission {
    private data class Ticket(val epoch: Long, val generation: Long)
    private var pending: Ticket? = null

    fun begin(epoch: Long?, generation: Long): Boolean {
        if (epoch == null) return false
        val next = Ticket(epoch, generation)
        if (pending == next) return false
        pending = next
        return true
    }

    fun consume(epoch: Long?, generation: Long): Long? {
        val ticket = pending ?: return null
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

    fun cancel() { pending = null }
}
