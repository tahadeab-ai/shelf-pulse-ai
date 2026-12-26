package com.shelfpulse.ai.ui.theme

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Appearance has its own app-private preferences. Dark remains the safe default. */
internal class ShelfPulseThemeStorage(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        ShelfPulseThemePreference.FILE_NAME, Context.MODE_PRIVATE
    )

    fun read(): ShelfPulseThemeMode = runCatching {
        ShelfPulseThemePreference.decode(preferences.getString(ShelfPulseThemePreference.MODE_KEY, null))
    }.getOrDefault(ShelfPulseThemeMode.DARK)

    suspend fun save(mode: ShelfPulseThemeMode): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val value = ShelfPulseThemePreference.encode(mode)
            preferences.edit().putString(ShelfPulseThemePreference.MODE_KEY, value).commit() &&
                preferences.getString(ShelfPulseThemePreference.MODE_KEY, null) == value
        }.getOrDefault(false)
    }
}
