package com.shelfpulse.ai.ui.screens

import org.junit.Assert.*
import org.junit.Test

class SnapPhotoPickerLifecycleTest {
    @Test fun absentTabStillConsumesOwnPhysicalResult() {
        val receiver = PickerResultReceiver<String>()
        val consumed = mutableListOf<String>()
        var cleared = false
        val unbind = receiver.bind { _, _ -> fail("Departed screen must not receive selection") }
        unbind()
        finishPickerResult("A", discard = true, eligible = false, value = "synthetic",
            clear = { cleared = true }, consume = { consumed += it; 4L }, deliver = receiver::deliver)
        assertTrue(cleared)
        assertEquals(listOf("A"), consumed)
    }

    @Test fun recreationRetainsIdentityAndOnlyCurrentReceiver() {
        val receiver = PickerResultReceiver<String>()
        val retired = receiver.bind { _, _ -> fail("Old receiver called") }
        val seen = mutableListOf<Pair<String, Long?>>()
        receiver.bind { value, epoch -> seen += value to epoch }
        retired() // Out-of-order old disposal must not unregister successor.
        val consumed = mutableListOf<String>()
        finishPickerResult("saved-A", discard = false, eligible = true, value = "synthetic",
            clear = {}, consume = { consumed += it; 9L }, deliver = receiver::deliver)
        assertEquals(listOf("saved-A"), consumed)
        assertEquals(listOf("synthetic" to 9L), seen)
    }

    @Test fun returningToTabCannotReviveInvalidatedSelection() {
        val receiver = PickerResultReceiver<String>()
        receiver.bind { _, _ -> fail("Invalidated selection must not be revived") }
        var physical = "A"
        finishPickerResult(physical, discard = true, eligible = true, value = "synthetic",
            clear = { physical = "" }, consume = { assertEquals("A", it); 7L }, deliver = receiver::deliver)
        assertEquals("", physical)
    }

    @Test fun canceledOrProcessRestoredUnknownResultNeverReplacesTicket() {
        val receiver = PickerResultReceiver<String>()
        receiver.bind { _, _ -> fail("No payload permitted") }
        val consumed = mutableListOf<String>()
        finishPickerResult("saved-A", discard = false, eligible = true, value = null,
            clear = {}, consume = { consumed += it; null }, deliver = receiver::deliver)
        finishPickerResult(null, discard = false, eligible = true, value = "synthetic",
            clear = { fail("Unknown result cannot clear") },
            consume = { fail("Unknown result cannot consume"); null }, deliver = receiver::deliver)
        assertEquals(listOf("saved-A"), consumed)
    }

    @Test fun resultBeforeRecreatedReceiverIsConsumedWithReselectNoticeNotReplay() {
        val receiver = PickerResultReceiver<String>()
        var physical: String? = "A"
        val consumed = mutableListOf<String>()
        var reselectNotice = false
        finishPickerResult(physical, discard = false, eligible = true, value = "synthetic",
            clear = { physical = null },
            consume = { consumed += it; 7L }, deliver = receiver::deliver,
            onUndelivered = { reselectNotice = true })
        receiver.bind { _, _ -> fail("Payload cannot be replayed") }
        assertNull(physical)
        assertEquals(listOf("A"), consumed)
        assertTrue(reselectNotice)
    }

    @Test fun invalidCanceledOrExpiredResultsDoNotShowRestorationNotice() {
        val receiver = PickerResultReceiver<String>()
        for ((discard, eligible, value) in listOf(
            Triple(true, true, "synthetic"), Triple(false, false, "synthetic"),
            Triple(false, true, null)
        )) {
            finishPickerResult("A", discard, eligible, value, clear = {},
                consume = { 7L }, deliver = receiver::deliver,
                onUndelivered = { fail("Discarded or canceled result must not show notice") })
        }
        finishPickerResult("stale-A", false, true, "synthetic", clear = {},
            consume = { null }, deliver = receiver::deliver,
            onUndelivered = { fail("Expired result must not show restoration notice") })
    }
}
