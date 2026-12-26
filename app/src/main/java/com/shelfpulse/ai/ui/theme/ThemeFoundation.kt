package com.shelfpulse.ai.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Semantic foundation for the migrated shell and future adaptive screens. Explicit foreground/background
 * roles avoid the legacy Slate900 ambiguity (both page and filled controls).
 * The legacy dark screen theme remains unchanged.
 *
 * All values are opaque sRGB ARGB. Image-space drawing must use the separate
 * fixed overlay palette, not the adaptive surface/foreground roles.
 */
internal data class ThemeColorPair(val background: Long, val foreground: Long)

internal data class ThemeStatusColors(val foreground: Long, val container: Long)

internal data class ShelfPulseSemanticPalette(
    val page: ThemeColorPair,
    val surface: ThemeColorPair,
    val raisedSurface: ThemeColorPair,
    val mutedText: Long,
    val controlOutline: Long,
    val primaryAction: ThemeColorPair,
    val secondaryAction: ThemeColorPair,
    val success: ThemeStatusColors,
    val info: ThemeStatusColors,
    val warning: ThemeStatusColors,
    val danger: ThemeStatusColors
)

internal object ShelfPulseThemeFoundation {
    // Preserve the recognizable dark page/surface and action hues. The
    // adaptive UI uses explicitly contrasting semantic roles; existing
    // dark screens retain their exact current colors until separately migrated.
    val dark = ShelfPulseSemanticPalette(
        page = ThemeColorPair(0xFF0F172A, 0xFFF1F5F9),
        surface = ThemeColorPair(0xFF1E293B, 0xFFF1F5F9),
        raisedSurface = ThemeColorPair(0xFF334155, 0xFFF1F5F9),
        mutedText = 0xFFCBD5E1,
        controlOutline = 0xFF94A3B8,
        primaryAction = ThemeColorPair(0xFF10B981, 0xFF0F172A),
        secondaryAction = ThemeColorPair(0xFF06B6D4, 0xFF0F172A),
        success = ThemeStatusColors(0xFF34D399, 0xFF064E3B),
        info = ThemeStatusColors(0xFF22D3EE, 0xFF164E63),
        warning = ThemeStatusColors(0xFFFBBF24, 0xFF78350F),
        danger = ThemeStatusColors(0xFFFDA4AF, 0xFF881337)
    )

    val light = ShelfPulseSemanticPalette(
        page = ThemeColorPair(0xFFF8FAFC, 0xFF0F172A),
        surface = ThemeColorPair(0xFFFFFFFF, 0xFF0F172A),
        raisedSurface = ThemeColorPair(0xFFE2E8F0, 0xFF0F172A),
        mutedText = 0xFF475569,
        controlOutline = 0xFF64748B,
        primaryAction = ThemeColorPair(0xFF065F46, 0xFFFFFFFF),
        secondaryAction = ThemeColorPair(0xFF155E75, 0xFFFFFFFF),
        success = ThemeStatusColors(0xFF065F46, 0xFFD1FAE5),
        info = ThemeStatusColors(0xFF155E75, 0xFFCFFAFE),
        warning = ThemeStatusColors(0xFF92400E, 0xFFFEF3C7),
        danger = ThemeStatusColors(0xFFBE123C, 0xFFFFE4E6)
    )

    fun semantic(mode: ShelfPulseThemeMode, systemDark: Boolean): ShelfPulseSemanticPalette =
        if (mode.resolvesDark(systemDark)) dark else light

    private fun Long.color() = Color(this)

    /** Material3 adapter for contrast-safe migrated surfaces. */
    fun material(mode: ShelfPulseThemeMode, systemDark: Boolean): ColorScheme {
        val p = semantic(mode, systemDark)
        val darkTheme = mode.resolvesDark(systemDark)
        val inverse = if (darkTheme) light else dark
        val primary = p.primaryAction.background.color()
        val onPrimary = p.primaryAction.foreground.color()
        val secondary = p.secondaryAction.background.color()
        val onSecondary = p.secondaryAction.foreground.color()
        val background = p.page.background.color()
        val onBackground = p.page.foreground.color()
        val surface = p.surface.background.color()
        val onSurface = p.surface.foreground.color()
        val variant = p.raisedSurface.background.color()
        val onVariant = p.mutedText.color()
        val outline = p.controlOutline.color()
        val successContainer = p.success.container.color()
        val successText = p.success.foreground.color()
        val infoContainer = p.info.container.color()
        val infoText = p.info.foreground.color()
        val warningContainer = p.warning.container.color()
        val warningText = p.warning.foreground.color()
        val dangerContainer = p.danger.container.color()
        val dangerText = p.danger.foreground.color()
        val inverseSurface = inverse.surface.background.color()
        val inverseOnSurface = inverse.surface.foreground.color()
        val inversePrimary = inverse.primaryAction.background.color()
        // Keep both branches explicit to avoid silently inheriting Material's
        // unrelated default primary/error roles in either appearance.
        return if (darkTheme) darkColorScheme(
            primary = primary, onPrimary = onPrimary,
            primaryContainer = successContainer, onPrimaryContainer = successText,
            inversePrimary = inversePrimary,
            secondary = secondary, onSecondary = onSecondary,
            secondaryContainer = infoContainer, onSecondaryContainer = infoText,
            tertiary = warningText, onTertiary = onPrimary,
            tertiaryContainer = warningContainer, onTertiaryContainer = warningText,
            background = background, onBackground = onBackground,
            surface = surface, onSurface = onSurface,
            surfaceVariant = variant, onSurfaceVariant = onVariant,
            surfaceTint = primary, inverseSurface = inverseSurface, inverseOnSurface = inverseOnSurface,
            error = dangerText, onError = onPrimary,
            errorContainer = dangerContainer, onErrorContainer = dangerText,
            outline = outline, outlineVariant = outline, scrim = Color.Black,
            surfaceBright = if (darkTheme) variant else surface,
            surfaceDim = if (darkTheme) background else variant,
            surfaceContainerLowest = if (darkTheme) background else surface,
            surfaceContainerLow = background, surfaceContainer = surface,
            surfaceContainerHigh = variant, surfaceContainerHighest = variant
        ) else lightColorScheme(
            primary = primary, onPrimary = onPrimary,
            primaryContainer = successContainer, onPrimaryContainer = successText,
            inversePrimary = inversePrimary,
            secondary = secondary, onSecondary = onSecondary,
            secondaryContainer = infoContainer, onSecondaryContainer = infoText,
            tertiary = warningText, onTertiary = onPrimary,
            tertiaryContainer = warningContainer, onTertiaryContainer = warningText,
            background = background, onBackground = onBackground,
            surface = surface, onSurface = onSurface,
            surfaceVariant = variant, onSurfaceVariant = onVariant,
            surfaceTint = primary, inverseSurface = inverseSurface, inverseOnSurface = inverseOnSurface,
            error = dangerText, onError = onPrimary,
            errorContainer = dangerContainer, onErrorContainer = dangerText,
            outline = outline, outlineVariant = outline, scrim = Color.Black,
            surfaceBright = if (darkTheme) variant else surface,
            surfaceDim = if (darkTheme) background else variant,
            surfaceContainerLowest = if (darkTheme) background else surface,
            surfaceContainerLow = background, surfaceContainer = surface,
            surfaceContainerHigh = variant, surfaceContainerHighest = variant
        )
    }
}

/** Fixed image-space tokens; never invert based on theme or system mode.
 * Image and camera overlays must remain legible against arbitrary frames.
 * Existing canvas colors are unchanged by this declaration.
 */
internal object ShelfPulseImageOverlayPalette {
    val backdrop = Slate900
    val strongBackdrop = Slate950
    val label = White
    val positive = Emerald400
    val tracked = Cyan400
    val selected = Amber400
    val excluded = Rose500
}

/** Explicit roles for migrated controls, even when legacy Material3 Dark is retained elsewhere. */
@Composable
internal fun currentAdaptivePalette(): ShelfPulseSemanticPalette =
    if (LocalShelfPulseShellDark.current) ShelfPulseThemeFoundation.dark else ShelfPulseThemeFoundation.light
