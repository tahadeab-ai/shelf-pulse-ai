package com.shelfpulse.ai.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

internal val LegacyDarkColorScheme = darkColorScheme(
    primary = Emerald500,
    onPrimary = Slate900,
    primaryContainer = Slate800,
    onPrimaryContainer = Emerald400,
    secondary = Cyan500,
    onSecondary = Slate900,
    secondaryContainer = Slate700,
    onSecondaryContainer = Cyan400,
    tertiary = Sky400,
    background = Slate900,
    onBackground = Slate100,
    surface = Slate800,
    onSurface = Slate100,
    surfaceVariant = Slate700,
    onSurfaceVariant = Slate400,
    error = Rose500
)

@Composable
fun ShelfPulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LegacyDarkColorScheme,
        typography = ShelfPulseTypography,
        content = content
    )
}

/** Only the migrated shell and settings use this adaptive palette. */
internal fun shellColorScheme(mode: ShelfPulseThemeMode, systemDark: Boolean): ColorScheme =
    if (mode.resolvesDark(systemDark)) LegacyDarkColorScheme
    else ShelfPulseThemeFoundation.material(mode, systemDark)

internal val LocalShelfPulseShellDark = staticCompositionLocalOf { true }

@Composable
internal fun ShelfPulseShellTheme(mode: ShelfPulseThemeMode, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val dark = mode.resolvesDark(systemDark)
    CompositionLocalProvider(LocalShelfPulseShellDark provides dark) {
        MaterialTheme(colorScheme = shellColorScheme(mode, systemDark), typography = ShelfPulseTypography, content = content)
    }
}

/** Legacy scan/history/dialog controls still have fixed dark colors. */
@Composable
internal fun LegacyShelfPulseContent(content: @Composable () -> Unit) {
    ShelfPulseTheme {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
            LocalShelfPulseShellDark provides true,
            content = content
        )
    }
}
