package com.shelfpulse.ai.ui.theme

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow

class HistoryPaletteTest {
    @Test fun exactSyncAndVariancePresentationRolesInBothAppearances() {
        listOf(false, true).forEach { dark ->
            val palette = historyPalette(dark)
            assertEquals(palette.success, palette.historySyncStatus("SYNCED"))
            listOf("QUEUED", "HELD", "SENDING").forEach { assertEquals(palette.warning, palette.historySyncStatus(it)) }
            listOf("FAILED", "UNCERTAIN").forEach { assertEquals(palette.danger, palette.historySyncStatus(it)) }
            listOf("LOCAL_ONLY", "unknown").forEach { assertEquals(palette.neutralHistoryStatus(), palette.historySyncStatus(it)) }
            assertEquals(palette.success, palette.historyVarianceStatus(1))
            assertEquals(palette.danger, palette.historyVarianceStatus(-1))
            assertEquals(palette.neutralHistoryStatus(), palette.historyVarianceStatus(0))
        }
    }

    @Test fun actualHistoryRolePairsMeetOpaqueContrastRequirements() {
        listOf(false, true).forEach { dark ->
            val p = historyPalette(dark)
            val statuses = listOf(p.success, p.info, p.warning, p.danger, p.neutralHistoryStatus())
            (listOf(p.page, p.surface, p.raisedSurface, p.primaryAction, p.secondaryAction)).forEach {
                assertContrast(it.foreground, it.background, 4.5)
            }
            listOf(p.page, p.surface, p.raisedSurface).forEach {
                assertContrast(p.mutedText, it.background, 4.5)
                assertContrast(p.controlOutline, it.background, 3.0)
                statuses.forEach { status -> assertContrast(status.foreground, it.background, 4.5) }
            }
            statuses.forEach { assertContrast(it.foreground, it.container, 4.5) }
            assertContrast(p.primaryAction.background, p.page.background, 4.5)
        }
    }

    private fun assertContrast(fg: Long, bg: Long, minimum: Double) {
        assertEquals(255L, fg shr 24 and 255)
        assertEquals(255L, bg shr 24 and 255)
        fun luminance(v: Long): Double {
            fun value(shift: Int): Double {
                val n = ((v shr shift) and 255).toDouble() / 255.0
                return if (n <= 0.04045) n / 12.92 else ((n + 0.055) / 1.055).pow(2.4)
            }
            return .2126 * value(16) + .7152 * value(8) + .0722 * value(0)
        }
        val a = luminance(fg)
        val b = luminance(bg)
        assertTrue("History contrast ${fg.toString(16)} on ${bg.toString(16)}",
            (maxOf(a,b) + .05) / (minOf(a,b) + .05) >= minimum)
    }
}
