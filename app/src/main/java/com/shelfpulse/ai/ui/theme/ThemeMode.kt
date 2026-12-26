package com.shelfpulse.ai.ui.theme

/**
 * Theme preference contract for the migrated shell and future adaptive screens.
 * Stable storage identifiers are independent of translated labels or enum order.
 * Existing installations default to DARK so an absent/unknown value cannot
 * silently change their current appearance.
 */
internal enum class ShelfPulseThemeMode(val storedValue: String) {
    DARK("dark"),
    LIGHT("light"),
    SYSTEM("system");

    fun resolvesDark(systemDark: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        SYSTEM -> systemDark
    }

    companion object {
        fun fromStoredValue(value: String?): ShelfPulseThemeMode =
            entries.firstOrNull { it.storedValue == value } ?: DARK
    }
}

/** Reserved only for appearance; never share sync or updater preferences. */
internal object ShelfPulseThemePreference {
    const val FILE_NAME = "appearance_preferences"
    const val MODE_KEY = "theme_mode"

    fun decode(value: String?): ShelfPulseThemeMode = ShelfPulseThemeMode.fromStoredValue(value)
    fun encode(mode: ShelfPulseThemeMode): String = mode.storedValue
}
