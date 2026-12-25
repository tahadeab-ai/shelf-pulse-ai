package com.shelfpulse.ai.data.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class SyncStorageIssue { REAUTH_REQUIRED, UNAVAILABLE }
internal data class SyncPreferenceState(
    val config: SyncConfig = SyncConfig(),
    val connectionId: String? = null,
    val issue: SyncStorageIssue? = null
) {
    fun binding(): SyncBinding? {
        val id = connectionId ?: return null
        val url = runCatching { checkedSyncUrl(config.endpointUrl, debugLoopback = false) }.getOrNull() ?: return null
        if (!config.enabled || issue != null) return null
        val authority = if (url.port == -1) url.host else "${url.host}:${url.port}"
        return SyncBinding(id, "${url.protocol}://$authority", config.preset)
    }
}

internal data class SyncBinding(val connectionId: String, val destination: String, val preset: ConnectorPreset) {
    // Origin + preset + opaque connection discriminator. Never include URL
    // path, query, token, or a hash derived from the credential.
    val recipientLabel: String get() = "$destination (${preset.name}) #${connectionId.takeLast(8)}"
}
// A process-local generation is deliberately nonsecret and shared by Activity
// instances. Drafts cannot outlive a credential mutation, including a failed
// write or a disconnect/reconnect to an apparently identical configuration.
internal data class SyncSettingsDraft(val generation: Long, val state: SyncPreferenceState)
internal data class SyncSettingsMutation(
    val previousConnection: String?,
    val binding: SyncBinding?,
    val issue: SyncStorageIssue?
)
internal class SyncSettingsChangedException : IllegalStateException("Sync settings changed; reopen settings")
internal class SyncStorageUnavailableException : IllegalStateException("Secure sync storage is unavailable")

internal data class SyncSaveAdmission(val status: String, val connectionId: String? = null, val recipientLabel: String? = null)

/** A config and its opaque connection ID are committed atomically in one
 * authenticated encrypted store. No legacy secret is ever read or migrated.
 * Reauthentication is required and old queue rows remain unbound.
 */
@Suppress("DEPRECATION") // Requested Jetpack Keystore-backed encrypted preference API; pinned stable 1.1.0.
class SyncPreferences(context: Context) {
    private val app = context.applicationContext

    private fun discardLegacy(): Boolean {
        val legacy = app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
        val hasLegacy = listOf(KEY_ENABLED, KEY_PRESET, KEY_ENDPOINT, KEY_TOKEN, KEY_AUTO_SYNC).any(legacy::contains)
        if (!hasLegacy && !legacy.getBoolean(KEY_REAUTH, false)) return false
        // A nonsecret reauthentication marker survives failure/crash before the
        // encrypted reauthentication flag is committed. No plaintext token is read.
        cachedState = SyncPreferenceState(issue = SyncStorageIssue.REAUTH_REQUIRED)
        if (hasLegacy) check(legacy.edit().clear().putBoolean(KEY_REAUTH, true).commit()) { "Legacy sync storage could not be cleared" }
        return true
    }

    private fun blockPrefs(): SharedPreferences =
        app.getSharedPreferences(BLOCK_NAME, Context.MODE_PRIVATE)

    private fun blockPersisted(): Boolean = blockPrefs().getBoolean(KEY_BLOCKED, false)

    private fun persistBlock(): Boolean = blockPrefs().edit().putBoolean(KEY_BLOCKED, true).commit()

    private fun clearBlock(): Boolean = blockPrefs().edit().remove(KEY_BLOCKED).commit()

    private fun persistConfirmedDisconnect(): Boolean =
        blockPrefs().edit().putBoolean(KEY_DISCONNECT_CONFIRMED, true).commit()

    // Only a new, successfully published connection clears the revocation proof.
    private fun clearBlockAfterSave(): Boolean =
        blockPrefs().edit().remove(KEY_BLOCKED).remove(KEY_DISCONNECT_CONFIRMED).commit()

    private fun securePrefs(): SharedPreferences {
        cachedPrefs?.let { return it }
        val key = MasterKey.Builder(app, MASTER_ALIAS).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(app, SECURE_NAME, key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM).also { cachedPrefs = it }
    }

    private fun readLocked(prefs: SharedPreferences): SyncPreferenceState {
        if (prefs.getBoolean(KEY_REAUTH, false)) return SyncPreferenceState(issue = SyncStorageIssue.REAUTH_REQUIRED)
        val config = SyncConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            preset = ConnectorPreset.valueOf(prefs.getString(KEY_PRESET, ConnectorPreset.GENERIC_WEBHOOK.name)!!),
            endpointUrl = prefs.getString(KEY_ENDPOINT, "") ?: "",
            bearerToken = prefs.getString(KEY_TOKEN, "") ?: "",
            autoSyncOnSave = prefs.getBoolean(KEY_AUTO_SYNC, false)
        )
        if (!config.enabled) return SyncPreferenceState()
        val id = prefs.getString(KEY_CONNECTION, null)
        check(!id.isNullOrBlank() && runCatching { UUID.fromString(id) }.isSuccess) { "Invalid sync binding" }
        checkedSyncUrl(config.endpointUrl, debugLoopback = false)
        return SyncPreferenceState(config, id)
    }

    /** Call on I/O when opening settings, worker, or application prewarm. */
    internal fun readState(): SyncPreferenceState = synchronized(lock) {
        if (secureWriteFailed) return@synchronized SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
        try {
            if (blockPersisted()) return@synchronized SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE).also { cachedState = it }
            val legacy = discardLegacy()
            val prefs = securePrefs()
            if (legacy) {
                check(prefs.edit().clear().putBoolean(KEY_REAUTH, true).commit())
                check(app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE).edit().remove(KEY_REAUTH).commit())
            }
            readLocked(prefs).also { cachedState = it }
        } catch (_: Exception) {
            SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE).also { cachedState = it; cachedPrefs = null }
        }
    }

    /** Read after a snapshot of queued connection IDs. A temporary Keystore
     * failure is not revocation; only confirmed credential removal permits
     * local retirement when the secure store cannot be read. */
    internal fun readQueueRetirementProof(): SyncQueueRetirementProof? = synchronized(lock) {
        val current = readState()
        val confirmed = disconnectConfirmedInProcess ||
            runCatching { blockPrefs().getBoolean(KEY_DISCONNECT_CONFIRMED, false) }.getOrDefault(false)
        queueRetirementProof(current, confirmed)
    }

    /** Main-thread admission cannot wait on Keystore or disk; unavailable or
     * not-yet-loaded configuration is a held local save, never a send.
     */
    internal fun captureAutoSave(): SyncSaveAdmission {
        val state = cachedState ?: return SyncSaveAdmission("HELD")
        if (state.issue != null) return SyncSaveAdmission("HELD")
        if (!state.config.enabled || !state.config.autoSyncOnSave) return SyncSaveAdmission("LOCAL_ONLY")
        val binding = state.binding() ?: return SyncSaveAdmission("HELD")
        return SyncSaveAdmission("QUEUED", binding.connectionId, binding.recipientLabel)
    }

    internal fun captureManualBinding(): SyncBinding? = cachedState?.binding()

    internal fun openSettingsDraft(): SyncSettingsDraft = synchronized(lock) {
        SyncSettingsDraft(mutableSettingsGeneration.value, readState())
    }

    internal fun admitSettingsTest(generation: Long): Result<Unit> = synchronized(lock) {
        if (generation != mutableSettingsGeneration.value) {
            return@synchronized Result.failure(SyncSettingsChangedException())
        }
        if (readState().issue == SyncStorageIssue.UNAVAILABLE) {
            return@synchronized Result.failure(SyncStorageUnavailableException())
        }
        Result.success(Unit)
    }

    internal fun updateSettingsDraft(
        generation: Long, config: SyncConfig, explicitDisconnect: Boolean = false
    ): Result<SyncSettingsMutation> = synchronized(lock) {
        if (generation != mutableSettingsGeneration.value) {
            return@synchronized Result.failure(SyncSettingsChangedException())
        }
        val previousConnection = readState().binding()?.connectionId
        val result = if (explicitDisconnect) clearSyncCredentials() else saveSyncConfig(config)
        result.map {
            val after = readState()
            SyncSettingsMutation(previousConnection, after.binding(), after.issue)
        }
    }

    fun saveSyncConfig(config: SyncConfig): Result<Unit> = synchronized(lock) {
        // Do not erase a valid connection for an invalid new draft.
        val normalized = config.copy(endpointUrl = config.endpointUrl.trim(), bearerToken = config.bearerToken.trim())
        if (normalized.enabled && runCatching { checkedSyncUrl(normalized.endpointUrl, debugLoopback = false) }.isFailure) {
            return@synchronized Result.failure(IllegalArgumentException("A valid HTTPS sync endpoint is required"))
        }
        // Refresh under the same lock as the write. An unavailable read
        // supplies a default disabled config, not permission to erase it.
        val previous = readState()
        if (previous.issue == SyncStorageIssue.UNAVAILABLE) {
            return@synchronized Result.failure(SyncStorageUnavailableException())
        }
        if (!normalized.enabled) return@synchronized clearSyncCredentials()
        advanceSettingsGeneration()
        try {
            val prefs = securePrefs()
            val id = connectionIdForSave(previous, normalized)
            // Fail closed while configuration is being replaced. Workers read a
            // coherent immutable state; a previous in-flight call cannot adopt the new config.
            cachedState = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
            check(persistBlock()) { "Sync safety marker could not be stored" }
            check(prefs.edit().clear()
                .putBoolean(KEY_ENABLED, true)
                .putString(KEY_PRESET, normalized.preset.name)
                .putString(KEY_ENDPOINT, normalized.endpointUrl)
                .putString(KEY_TOKEN, normalized.bearerToken)
                .putBoolean(KEY_AUTO_SYNC, normalized.autoSyncOnSave)
                .putString(KEY_CONNECTION, id).commit()) { "Encrypted sync write failed" }
            check(clearBlockAfterSave()) { "Sync safety marker could not be removed" }
            disconnectConfirmedInProcess = false
            secureWriteFailed = false
            cachedState = SyncPreferenceState(normalized, id)
            Result.success(Unit)
        } catch (_: Exception) {
            cachedState = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
            cachedPrefs = null
            secureWriteFailed = true
            Result.failure(SyncStorageUnavailableException())
        }
    }

    /** Explicit Disconnect / Revoke clears the encrypted sync configuration, not inventory. */
    fun clearSyncCredentials(): Result<Unit> = clearSyncCredentialsWithMarkerCleanup(::clearBlock)

    // The cleanup boundary is injectable for the offline instrumented fixture;
    // production always uses the durable SharedPreferences marker removal.
    internal fun clearSyncCredentialsWithMarkerCleanup(clearMarker: () -> Boolean): Result<Unit> = synchronized(lock) {
        advanceSettingsGeneration()
        cachedState = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
        try {
            // Persist the denial before deleting credentials. If this marker
            // cannot be written, still attempt removal; a failure must not
            // claim durable blocking across restart.
            runCatching { persistBlock() }
            discardLegacy()
            // Remove the named sync store even if the Keystore is inaccessible.
            // Never touch the inventory database or other preferences.
            cachedPrefs = null
            check(app.deleteSharedPreferences(SECURE_NAME)) { "Sync credentials could not be removed" }
            check(app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE).edit().clear().commit())
            // Credential and legacy stores have actually been removed. Keep
            // this nonsecret proof even if reopening the Keystore is impossible.
            disconnectConfirmedInProcess = true
            val retirementProofPersisted = runCatching { persistConfirmedDisconnect() }.getOrDefault(false)
            val markerCleared = runCatching { clearMarker() }.getOrDefault(false)
            secureWriteFailed = !markerCleared || !retirementProofPersisted
            cachedState = if (!secureWriteFailed) SyncPreferenceState() else SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
            Result.success(Unit)
        } catch (_: Exception) {
            cachedState = SyncPreferenceState(issue = SyncStorageIssue.UNAVAILABLE)
            secureWriteFailed = true
            Result.failure(IllegalStateException("Secure sync credentials could not be removed"))
        }
    }

    companion object {
        private val lock = Any()
        private val mutableSettingsGeneration = MutableStateFlow(0L)
        internal val settingsGeneration: StateFlow<Long> get() = mutableSettingsGeneration
        private fun advanceSettingsGeneration() { mutableSettingsGeneration.value += 1L }
        private var cachedPrefs: SharedPreferences? = null
        private var secureWriteFailed = false
        private var disconnectConfirmedInProcess = false
        @Volatile private var cachedState: SyncPreferenceState? = null
        internal const val LEGACY_NAME = "shelfpulse_sync_prefs"
        internal const val SECURE_NAME = "shelfpulse_secure_sync_v1"
        internal const val BLOCK_NAME = "shelfpulse_sync_safety"
        internal const val KEY_BLOCKED = "blocked"
        internal const val KEY_DISCONNECT_CONFIRMED = "disconnect_confirmed"
        private const val MASTER_ALIAS = "shelfpulse_sync_master_v1"
        private const val KEY_ENABLED = "sync_enabled"
        private const val KEY_PRESET = "sync_preset"
        private const val KEY_ENDPOINT = "sync_endpoint"
        private const val KEY_TOKEN = "sync_token"
        private const val KEY_AUTO_SYNC = "sync_auto_on_save"
        private const val KEY_CONNECTION = "sync_connection_id"
        private const val KEY_REAUTH = "sync_reauthentication_required"
    }
}

/** Only auto-sync preference changes retain the connection ID; account token,
 * destination, connector type and reconnect rotate it, never derive from a secret. */
internal fun connectionIdForSave(previous: SyncPreferenceState, next: SyncConfig): String {
    val old = previous.config
    return previous.connectionId?.takeIf {
        previous.issue == null && old.enabled && next.enabled && old.preset == next.preset &&
            old.endpointUrl == next.endpointUrl && old.bearerToken == next.bearerToken
    } ?: UUID.randomUUID().toString()
}
