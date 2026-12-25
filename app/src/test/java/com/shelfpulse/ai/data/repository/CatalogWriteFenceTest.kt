package com.shelfpulse.ai.data.repository

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CatalogWriteFenceTest {
    @Test fun laterConfirmationWinsEvenWhenWallClockMovesBackward() = runBlocking {
        val fence = CatalogWriteFence()
        val first = fence.confirm(9000L)
        val later = fence.confirm(100L)
        var name = ""
        assertTrue(fence.commit("sku", later) { name = "later" })
        assertFalse(fence.commit("sku", first) { name = "older" })
        assertFalse(fence.commit("sku", later) { name = "duplicate" })
        assertEquals("later", name)
        assertEquals(100L, later.wallTimeMs)
    }

    @Test fun failedNewerWriteDoesNotDiscardOlderConfirmedRecord() = runBlocking {
        val fence = CatalogWriteFence()
        val first = fence.confirm(100L)
        val later = fence.confirm(101L)
        assertTrue(runCatching { fence.commit("sku", later) { error("simulated failure") } }.isFailure)
        assertTrue(fence.commit("sku", first) {})
        assertTrue(fence.commit("sku", later) {})
        assertTrue(fence.commit("different", first) {})
    }
}
