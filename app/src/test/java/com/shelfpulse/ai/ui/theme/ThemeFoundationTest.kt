package com.shelfpulse.ai.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class ThemeFoundationTest {
    @Test fun stableValuesRoundTripAndUnknownFallsBackToCurrentDarkAppearance() {
        ShelfPulseThemeMode.entries.forEach { mode ->
            assertEquals(mode, ShelfPulseThemePreference.decode(ShelfPulseThemePreference.encode(mode)))
        }
        listOf(null, "", " DARK ", "Dark", "unknown").forEach {
            assertEquals(ShelfPulseThemeMode.DARK, ShelfPulseThemePreference.decode(it))
        }
        assertEquals(listOf("dark", "light", "system"), ShelfPulseThemeMode.entries.map { it.storedValue })
    }

    @Test fun explicitModeOverridesSystemAndSystemFollowsBothStates() {
        assertTrue(ShelfPulseThemeMode.DARK.resolvesDark(false))
        assertTrue(ShelfPulseThemeMode.DARK.resolvesDark(true))
        assertFalse(ShelfPulseThemeMode.LIGHT.resolvesDark(false))
        assertFalse(ShelfPulseThemeMode.LIGHT.resolvesDark(true))
        assertFalse(ShelfPulseThemeMode.SYSTEM.resolvesDark(false))
        assertTrue(ShelfPulseThemeMode.SYSTEM.resolvesDark(true))
        assertSame(ShelfPulseThemeFoundation.dark, ShelfPulseThemeFoundation.semantic(ShelfPulseThemeMode.DARK, false))
        assertSame(ShelfPulseThemeFoundation.light, ShelfPulseThemeFoundation.semantic(ShelfPulseThemeMode.LIGHT, true))
        assertSame(ShelfPulseThemeFoundation.light, ShelfPulseThemeFoundation.semantic(ShelfPulseThemeMode.SYSTEM, false))
        assertSame(ShelfPulseThemeFoundation.dark, ShelfPulseThemeFoundation.semantic(ShelfPulseThemeMode.SYSTEM, true))
    }

    @Test fun materialAdapterPreservesSemanticRolesAndFixedOverlayColors() {
        listOf(false, true).forEach { systemDark ->
            val p = ShelfPulseThemeFoundation.semantic(ShelfPulseThemeMode.SYSTEM, systemDark)
            val scheme = ShelfPulseThemeFoundation.material(ShelfPulseThemeMode.SYSTEM, systemDark)
            assertEquals(Color(p.page.background), scheme.background)
            assertEquals(Color(p.page.foreground), scheme.onBackground)
            assertEquals(Color(p.surface.background), scheme.surface)
            assertEquals(Color(p.surface.foreground), scheme.onSurface)
            assertEquals(Color(p.raisedSurface.background), scheme.surfaceVariant)
            assertEquals(Color(p.mutedText), scheme.onSurfaceVariant)
            assertEquals(Color(p.primaryAction.background), scheme.primary)
            assertEquals(Color(p.primaryAction.foreground), scheme.onPrimary)
            assertEquals(Color(p.controlOutline), scheme.outline)
            assertEquals(Color(p.surface.background), scheme.surfaceContainer)
            assertEquals(Color(p.raisedSurface.background), scheme.surfaceContainerHighest)
            assertEquals(Color(p.danger.container), scheme.errorContainer)
            assertEquals(Color(p.danger.foreground), scheme.onErrorContainer)
        }
        assertEquals(Slate900, ShelfPulseImageOverlayPalette.backdrop)
        assertEquals(Slate950, ShelfPulseImageOverlayPalette.strongBackdrop)
        assertEquals(White, ShelfPulseImageOverlayPalette.label)
        assertEquals(Emerald400, ShelfPulseImageOverlayPalette.positive)
        assertEquals(Cyan400, ShelfPulseImageOverlayPalette.tracked)
        assertEquals(Amber400, ShelfPulseImageOverlayPalette.selected)
        assertEquals(Rose500, ShelfPulseImageOverlayPalette.excluded)
    }

    @Test fun reservedSemanticOpaquePairsMeetContrastTargets() {
        listOf(ShelfPulseThemeFoundation.dark, ShelfPulseThemeFoundation.light).forEach { p ->
            val surfaces = listOf(p.page, p.surface, p.raisedSurface)
            val statuses = listOf(p.success, p.info, p.warning, p.danger)
            (surfaces + listOf(p.primaryAction, p.secondaryAction)).forEach {
                assertContrast(it.foreground, it.background, 4.5)
            }
            surfaces.forEach {
                assertContrast(p.mutedText, it.background, 4.5)
                assertContrast(p.controlOutline, it.background, 3.0)
                statuses.forEach { status -> assertContrast(status.foreground, it.background, 4.5) }
            }
            statuses.forEach {
                assertContrast(it.foreground, it.container, 4.5)
                // Filled tertiary/error Material roles use the same on-action
                // shade as primary; check those pairs too.
                assertContrast(p.primaryAction.foreground, it.foreground, 4.5)
            }
        }
    }

    @Test fun videoProgressFillTrackOutlineAndNumericLabelMeetContrastTargets() {
        listOf(ShelfPulseThemeFoundation.dark, ShelfPulseThemeFoundation.light).forEach { p ->
            // The raised track is intentionally subtle against the surrounding surface.
            // Its explicit outline provides the accessible boundary.
            assertContrast(p.primaryAction.background, p.raisedSurface.background, 3.0)
            assertContrast(p.controlOutline, p.raisedSurface.background, 3.0)
            assertContrast(p.controlOutline, p.surface.background, 3.0)
            assertContrast(p.primaryAction.background, p.surface.background, 3.0)
            assertContrast(p.mutedText, p.surface.background, 4.5)
        }
    }

    @Test fun darkShellRetainsExactLegacySchemeAndLightSystemResolve() {
        assertSame(LegacyDarkColorScheme, shellColorScheme(ShelfPulseThemeMode.DARK, false))
        assertSame(LegacyDarkColorScheme, shellColorScheme(ShelfPulseThemeMode.DARK, true))
        assertSame(LegacyDarkColorScheme, shellColorScheme(ShelfPulseThemeMode.SYSTEM, true))
        assertEquals(Slate900, shellColorScheme(ShelfPulseThemeMode.DARK, false).background)
        assertEquals(Emerald500, shellColorScheme(ShelfPulseThemeMode.DARK, false).primary)
        assertEquals(Slate900, shellColorScheme(ShelfPulseThemeMode.DARK, false).onPrimary)
        assertEquals(Color(ShelfPulseThemeFoundation.light.page.background), shellColorScheme(ShelfPulseThemeMode.LIGHT, true).background)
        assertEquals(Color(ShelfPulseThemeFoundation.light.page.background), shellColorScheme(ShelfPulseThemeMode.SYSTEM, false).background)
    }

    private fun assertContrast(foreground: Long, background: Long, minimum: Double) {
        assertEquals(255L, foreground shr 24 and 255L)
        assertEquals(255L, background shr 24 and 255L)
        val a = luminance(foreground)
        val b = luminance(background)
        val ratio = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        assertTrue("ARGB ${foreground.toString(16)} on ${background.toString(16)}: ${ratio}", ratio >= minimum)
    }

    private fun luminance(argb: Long): Double {
        fun linear(shift: Int): Double {
            val v = ((argb shr shift) and 255L).toDouble() / 255.0
            return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
    }
}
