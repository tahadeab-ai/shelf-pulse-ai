package com.shelfpulse.ai.data.sync

import com.shelfpulse.ai.BuildConfig
import com.shelfpulse.ai.domain.model.InventorySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** HTTPS only, except the explicit debug JVM loopback fixture. No redirects:
 * even an HTTPS redirect could relay an approved payload to a different host.
 */
internal fun checkedSyncUrl(endpoint: String, debugLoopback: Boolean = BuildConfig.DEBUG): URL {
    val url = try { URL(endpoint.trim()) } catch (_: Exception) {
        throw IllegalArgumentException("A valid HTTPS sync endpoint is required")
    }
    val https = url.protocol.equals("https", ignoreCase = true)
    val local = debugLoopback && url.protocol.equals("http", ignoreCase = true) &&
        (url.host.equals("localhost", ignoreCase = true) || url.host == "127.0.0.1")
    require((https || local) && url.host.isNotBlank() && url.userInfo == null && url.ref == null &&
        (url.port == -1 || url.port in 1..65535)) { "A valid HTTPS sync endpoint is required" }
    return url
}

internal fun safeSyncHttpError(code: Int): String = when (code) {
    401 -> "HTTP 401: Authentication failed"
    403 -> "HTTP 403: Access denied"
    404 -> "HTTP 404: Endpoint not found"
    in 300..399 -> "HTTP $code: Redirect refused; use the configured endpoint directly"
    in 500..599 -> "HTTP $code: Server error"
    else -> "HTTP $code: Sync request rejected"
}

/** Local-only request material. No credentials, raw payload or URL in logs. */
internal class PreparedSyncSession(
    val url: URL,
    val endpoint: String,
    val preset: ConnectorPreset,
    val bytes: ByteArray
) {
    override fun toString(): String = "PreparedSyncSession(<redacted>)"
}

class HttpSyncConnector : InventorySyncConnector {
    /** No URL connection or request stream may be acquired until the worker's
     * durable binding/revision admission has succeeded. */
    internal fun prepareSession(session: InventorySession, config: SyncConfig): Result<PreparedSyncSession> {
        val url = try { checkedSyncUrl(config.endpointUrl) } catch (_: IllegalArgumentException) {
            return Result.failure(IllegalArgumentException("A valid HTTPS sync endpoint is required"))
        }
        return try {
            Result.success(PreparedSyncSession(url, config.endpointUrl.trim(), config.preset,
                PayloadFormatter.format(session, config.preset).toByteArray(Charsets.UTF_8)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.failure(IllegalStateException("Unable to prepare the sync payload"))
        }
    }

    // Caller is already on Dispatchers.IO. The worker calls this immediately
    // after durable claim and secure admission, without another dispatcher hop.
    internal suspend fun pushPreparedSession(prepared: PreparedSyncSession, config: SyncConfig): Result<Unit> {
        if (prepared.endpoint != config.endpointUrl.trim() || prepared.preset != config.preset) {
            return Result.failure(IllegalStateException("Sync settings changed; review the connection"))
        }
        return performHttp(prepared.url, config, prepared.bytes).map { Unit }
    }

    override suspend fun pushSession(session: InventorySession, config: SyncConfig): Result<Unit> =
        withContext(Dispatchers.IO) {
            val prepared = prepareSession(session, config)
            if (prepared.isFailure) Result.failure(checkNotNull(prepared.exceptionOrNull()))
            else pushPreparedSession(prepared.getOrThrow(), config)
        }

    override suspend fun testConnection(config: SyncConfig): Result<String> =
        testConnection(config) { Result.success(Unit) }

    // The draft check runs on the actual I/O worker immediately before request
    // admission. Revocation cannot retract a request already admitted to transport.
    internal suspend fun testConnection(config: SyncConfig, admit: () -> Result<Unit>): Result<String> =
        withContext(Dispatchers.IO) {
            val url = try { checkedSyncUrl(config.endpointUrl) } catch (_: IllegalArgumentException) {
                return@withContext Result.failure(IllegalArgumentException("A valid HTTPS sync endpoint is required"))
            }
            val bytes = "{\"test\":true,\"source\":\"ShelfPulseAI/2.3 (Android)\",\"ping\":${System.currentTimeMillis()}}"
                .toByteArray(Charsets.UTF_8)
            val admission = admit()
            if (admission.isFailure) return@withContext Result.failure(checkNotNull(admission.exceptionOrNull()))
            performHttp(url, config, bytes).map { code -> "Connected successfully (HTTP $code)" }
        }

    private fun performHttp(url: URL, config: SyncConfig, bytes: ByteArray): Result<Int> {
        var connection: HttpURLConnection? = null
        try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 10000
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "ShelfPulseAI/2.3 (Android)")
                if (config.bearerToken.isNotBlank()) setRequestProperty("Authorization", "Bearer ${config.bearerToken.trim()}")
            }
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            return if (code in 200..299) Result.success(code) else Result.failure(IllegalStateException(safeSyncHttpError(code)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not propagate response bodies, raw exceptions, URLs, headers or credentials.
            return Result.failure(IllegalStateException("Unable to connect securely to the sync endpoint"))
        } finally {
            connection?.disconnect()
        }
    }
}
