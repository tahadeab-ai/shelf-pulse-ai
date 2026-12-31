package com.shelfpulse.ai.data.storage

import android.content.Context
import com.shelfpulse.ai.domain.model.ReportTimeZone
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The device-default choice is represented by an absent private preference. */
internal class ReportTimeZoneStorage(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "report_time_preferences", Context.MODE_PRIVATE
    )

    fun read(): String? = transaction.read {
        preferences.getString("zone_id", null)
    }

    fun observe(): StateFlow<String?> = transaction.observe {
        preferences.getString("zone_id", null)
    }

    fun resolve(): TimeZone = ReportTimeZone.resolve(read())

    suspend fun save(zoneId: String?): Boolean = withContext(Dispatchers.IO) {
        transaction.save(
            zoneId,
            readRaw = { preferences.getString("zone_id", null) },
            commitRaw = { raw ->
                val editor = preferences.edit()
                if (raw == null) editor.remove("zone_id")
                else editor.putString("zone_id", raw)
                editor.commit()
            }
        )
    }

    private companion object {
        // Activity recreation can create another storage instance in the same process.
        val transaction = ReportTimeZonePreferenceTransaction()
    }
}

/** Serializes writes to the single report timezone key without holding the read lock during disk I/O. */
internal class ReportTimeZonePreferenceTransaction {
    private data class Original(val raw: String?)
    private val writes = Mutex()
    private val stateLock = Any()
    // Non-null even for a previously absent key; readers do not see an uncommitted candidate.
    private var original: Original? = null
    private val changes = MutableStateFlow<String?>(null)
    private var observed = false

    fun observe(readRaw: () -> String?): StateFlow<String?> = synchronized(stateLock) {
        if (!observed) {
            changes.value = read(readRaw)
            observed = true
        }
        changes.asStateFlow()
    }

    fun read(readRaw: () -> String?): String? = synchronized(stateLock) {
        runCatching {
            val retained = original
            ReportTimeZone.decode(if (retained != null) retained.raw else readRaw())
        }.getOrNull()
    }

    suspend fun save(
        zoneId: String?,
        readRaw: () -> String?,
        commitRaw: (String?) -> Boolean
    ): Boolean = writes.withLock {
        if (!ReportTimeZone.isValid(zoneId)) return@withLock false
        val prior = synchronized(stateLock) {
            // If a prior rollback could not restore the cache, preserve its original snapshot.
            original ?: runCatching { Original(readRaw()) }.getOrNull()?.also { original = it }
        } ?: return@withLock false
        val value = zoneId
        val accepted = runCatching { commitRaw(value) && readRaw() == value }.getOrDefault(false)
        if (accepted) {
            synchronized(stateLock) {
                original = null
                changes.value = value
                observed = true
            }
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
