package com.shelfpulse.ai.ui.theme

import androidx.compose.runtime.Composable

/** History list roles only. Dialogs and image-space overlays retain their own palette. */
internal fun historyPalette(dark: Boolean): ShelfPulseSemanticPalette =
    if (dark) ShelfPulseThemeFoundation.dark else ShelfPulseThemeFoundation.light

@Composable
internal fun currentHistoryPalette(): ShelfPulseSemanticPalette = historyPalette(LocalShelfPulseShellDark.current)

internal fun ShelfPulseSemanticPalette.neutralHistoryStatus(): ThemeStatusColors =
    ThemeStatusColors(mutedText, raisedSurface.background)

/** Presentation mapping only; does not change sync admission or status values. */
internal fun ShelfPulseSemanticPalette.historySyncStatus(status: String): ThemeStatusColors = when (status) {
    "SYNCED" -> success
    "QUEUED", "HELD", "SENDING" -> warning
    "FAILED", "UNCERTAIN" -> danger
    else -> neutralHistoryStatus()
}

internal fun ShelfPulseSemanticPalette.historyVarianceStatus(variance: Int): ThemeStatusColors = when {
    variance > 0 -> success
    variance < 0 -> danger
    else -> neutralHistoryStatus()
}
