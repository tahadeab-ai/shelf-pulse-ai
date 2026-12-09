package com.shelfpulse.ai

import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.totalAuditedUnits
import org.junit.Assert.assertEquals
import org.junit.Test

class StoreSummaryTest {
    @Test
    fun totalAuditedUnits_emptyHistoryReturnsZero() {
        assertEquals(0L, totalAuditedUnits(emptyList()))
    }

    @Test
    fun totalAuditedUnits_usesDepthAdjustedCounts() {
        val sessions = listOf(
            InventorySession.fromFacings(shelfLocation = "Synthetic A", frontFacings = 3, depthMultiplier = 4),
            InventorySession.fromFacings(shelfLocation = "Synthetic B", frontFacings = 2)
        )

        assertEquals(14L, totalAuditedUnits(sessions))
    }

    @Test
    fun totalAuditedUnits_preservesTotalsAboveIntMax() {
        val sessions = listOf(
            InventorySession(shelfLocation = "Synthetic A", totalCount = Int.MAX_VALUE),
            InventorySession(shelfLocation = "Synthetic B", totalCount = 1)
        )

        assertEquals(2_147_483_648L, totalAuditedUnits(sessions))
    }
}
