package com.shelfpulse.ai.ui.theme

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Appearance has its own app-private preferences. Dark remains the safe default. */
internal class ShelfPulseThemeStorage(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        ShelfPulseThemePreference.FILE_NAME, Context.MODE_PRIVATE
    )

    fun read(): ShelfPulseThemeMode = transaction.read {
        preferences.getString(ShelfPulseThemePreference.MODE_KEY, null)
    }

    suspend fun save(mode: ShelfPulseThemeMode): Boolean = withContext(Dispatchers.IO) {
        transaction.save(
            mode,
            readRaw = { preferences.getString(ShelfPulseThemePreference.MODE_KEY, null) },
            commitRaw = { raw ->
                val editor = preferences.edit()
                if (raw == null) editor.remove(ShelfPulseThemePreference.MODE_KEY)
                else editor.putString(ShelfPulseThemePreference.MODE_KEY, raw)
                editor.commit()
            }
        )
    }

    private companion object {
        // Activity recreation can create another storage instance in the same process.
        val transaction = ShelfPulseThemePreferenceTransaction()
    }
}

/** Serializes writes to the single appearance key without holding the read lock during disk I/O. */
internal class ShelfPulseThemePreferenceTransaction {
    private data class Original(val raw: String?)
    private val writes = Mutex()
    private val stateLock = Any()
    // Non-null even for a previously absent key; readers do not see an uncommitted candidate.
    private var original: Original? = null

    fun read(readRaw: () -> String?): ShelfPulseThemeMode = synchronized(stateLock) {
        runCatching {
            val retained = original
            ShelfPulseThemePreference.decode(if (retained != null) retained.raw else readRaw())
        }.getOrDefault(ShelfPulseThemeMode.DARK)
    }

    suspend fun save(
        mode: ShelfPulseThemeMode,
        readRaw: () -> String?,
        commitRaw: (String?) -> Boolean
    ): Boolean = writes.withLock {
        val prior = synchronized(stateLock) {
            // If a prior rollback could not restore the cache, preserve its original snapshot.
            original ?: runCatching { Original(readRaw()) }.getOrNull()?.also { original = it }
        } ?: return@withLock false
        val value = ShelfPulseThemePreference.encode(mode)
        val accepted = runCatching { commitRaw(value) && readRaw() == value }.getOrDefault(false)
        if (accepted) {
            synchronized(stateLock) { original = null }
            true
        } else {
            // SharedPreferences.commit() changes its process cache before attempting the disk write.
            // Restore the exact prior raw string (or remove an originally absent key). Never report
            // the rejected save as successful, even when its restoration succeeds.
            runCatching { commitRaw(prior.raw) }
            val restored = runCatching { readRaw() == prior.raw }.getOrDefault(false)
            if (restored) synchronized(stateLock) { original = null }
            // If even cache restoration failed, retain the prior snapshot for this process.
            // A failed disk write cannot establish persistence across process death.
            false
        }
    }
}
