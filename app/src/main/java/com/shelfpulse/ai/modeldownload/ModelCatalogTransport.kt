package com.shelfpulse.ai.modeldownload

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.shelfpulse.ai.update.ReleaseContract
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Exact request capability: no arbitrary URL or caller-selected weight
 * path. Pair requests require the already pinned-signature-verified
 * offer; no Android pair-dispatch API is exposed until a durable receipt
 * and owned staging transaction exist.
 */
internal class ModelTransferRequest private constructor(
    val initial: URI,
    val limit: Long,
    val expectedSha256: String?,
    val catalogManifest: Boolean
) {
    companion object {
        fun catalog() = ModelTransferRequest(ModelCatalogContract.catalogUrl(),
            ModelCatalogContract.MAX_CATALOG.toLong(), null, true)
        fun signature() = ModelTransferRequest(ModelCatalogContract.signatureUrl(),
            ModelCatalogContract.MAX_SIGNATURE.toLong(), null, false)
        fun param(offer: VerifiedModelOffer) = ModelTransferRequest(offer.paramUrl,
            offer.descriptor.paramSize, offer.descriptor.paramSha256, false)
        fun bin(offer: VerifiedModelOffer) = ModelTransferRequest(offer.binUrl,
            offer.descriptor.binSize, offer.descriptor.binSha256, false)
    }
}

/** No Android/network dependency in this strict envelope/stream gate. */
internal object ModelBoundedTransfer {
    class NoCatalog : IOException("No published model catalog")
    class Rejected : IOException("Model transfer rejected")

    // A response body is lazy: reject redirects, status, invalid length or
    // encoding before the body is opened. The caller owns exact closure.
    interface Response : AutoCloseable {
        val code: Int
        val headerFields: Map<String?, List<String>?>
        fun body(): InputStream
    }

    internal data class ProjectedHeaders(val location: String?, val contentLength: Long, val contentType: String?)

    // The platform raw headerFields map, not convenience getters that can
    // collapse duplicates or map malformed Content-Length to unknown.
    // Reject ambiguous framing/case variants/combined values. This is the
    // observable Android projection, not a claim to inspect wire headers
    // discarded by the platform HTTP implementation.
    internal fun projectHeaders(fields: Map<String?, List<String>?>): ProjectedHeaders {
        require(fields.size <= 64)
        var valueCount = 0
        var totalChars = 0
        val relevant = mutableMapOf<String, String>()
        val interesting = setOf("content-length", "transfer-encoding", "content-encoding", "location", "content-type")
        for ((key, values) in fields) {
            if (key != null)
                require(key.length in 1..64 && key.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' })
            val entries = requireNotNull(values)
            require(entries.isNotEmpty())
            val name = key?.lowercase(Locale.ROOT)
            for (value in entries) {
                require(++valueCount <= 128)
                require(value.length <= 8192 && value.all { it in ' '..'~' || it == '\t' })
                totalChars += value.length + (key?.length ?: 0)
                require(totalChars <= 32768)
                if (name != null && name in interesting) {
                    require(value.isNotEmpty() && value == value.trim() && relevant.put(name, value) == null)
                }
            }
        }
        val length = relevant["content-length"]?.let {
            require(Regex("0|[1-9][0-9]{0,17}").matches(it))
            it.toLong()
        } ?: -1L
        val transfer = relevant["transfer-encoding"]
        require(transfer == null || (length == -1L && transfer.equals("chunked", ignoreCase = true)))
        val encoding = relevant["content-encoding"]
        require(encoding == null || encoding.equals("identity", ignoreCase = true))
        return ProjectedHeaders(relevant["location"], length, relevant["content-type"])
    }

    internal fun copyBody(input: InputStream, output: OutputStream, limit: Long,
        expectedSha256: String?, contentLength: Long, check: () -> Unit,
        progress: (Long) -> Unit = {}): Long {
        require(limit > 0 && (contentLength == -1L || contentLength in 1..limit))
        require(expectedSha256 == null || contentLength == -1L || contentLength == limit)
        val total = ReleaseContract.copyExact(input, output, limit, expectedSha256, check, progress)
        require(total > 0 && (contentLength == -1L || total == contentLength))
        check()
        return total
    }

    internal fun validatePairHeaders(headers: ProjectedHeaders, exactSize: Long) {
        require(exactSize > 0 && (headers.contentLength == -1L || headers.contentLength == exactSize))
        require(headers.location == null && headers.contentType?.equals("application/octet-stream", ignoreCase = true) == true)
    }

    private class OwnedBody(
        val length: Long,
        private val input: InputStream,
        private val response: Response,
        private val check: () -> Unit
    ) : InputStream() {
        private var closed = false
        override fun read(): Int {
            require(!closed)
            check()
            val result = input.read()
            check()
            return result
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            require(!closed)
            check()
            val result = input.read(b, off, len)
            check()
            return result
        }
        override fun close() {
            if (closed) return
            closed = true
            // A local file transaction may reject or cancel mid-body.
            // Still retire this exact response, and never dispatch another
            // if the owning connection's close is not settled.
            try { input.close() } finally { response.close() }
        }
    }

    private fun openBody(request: ModelTransferRequest, check: () -> Unit,
        open: (URI) -> Response): OwnedBody {
        var current = request.initial
        repeat(2) { hop ->
            check()
            val response = open(current)
            var handedOff = false
            try {
                check()
                val status = response.code
                check()
                val headers = projectHeaders(response.headerFields)
                check()
                if (status in setOf(301, 302, 303, 307, 308)) {
                    if (hop != 0) throw Rejected()
                    current = ModelCatalogContract.terminalRedirect(
                        request.initial, current, requireNotNull(headers.location))
                } else {
                    if (status == 404 && request.catalogManifest && hop == 0) throw NoCatalog()
                    if (status != 200) throw Rejected()
                    require(headers.location == null)
                    val length = headers.contentLength
                    require(length == -1L || length in 1..request.limit)
                    require(request.expectedSha256 == null || length == -1L || length == request.limit)
                    // Signed binary release assets are published with this
                    // exact media type. Catalog transport retains its existing
                    // framing policy. MIME is not a substitute for byte pins.
                    if (request.expectedSha256 != null) validatePairHeaders(headers, request.limit)
                    check()
                    val input = response.body()
                    try {
                        check()
                        val body = OwnedBody(length, input, response, check)
                        handedOff = true
                        return body
                    } catch (failure: Throwable) {
                        input.close()
                        throw failure
                    }
                }
            } finally {
                if (!handedOff) response.close()
            }
        }
        throw Rejected()
    }

    fun execute(request: ModelTransferRequest, output: OutputStream,
        check: () -> Unit, open: (URI) -> Response, progress: (Long) -> Unit = {}): Long =
        openBody(request, check, open).use { input ->
            copyBody(input, output, request.limit, request.expectedSha256, input.length, check, progress)
        }

    // Only known-hash release pair requests derived from a sealed offer
    // may hand a streaming response to the immutable store. The exact
    // store then enforces full size, digest, EOF and retained-file reproof.
    internal fun openPairStream(request: ModelTransferRequest, check: () -> Unit,
        open: (URI) -> Response): InputStream {
        require(request.expectedSha256 != null && !request.catalogManifest)
        return openBody(request, check, open)
    }
}

/**
 * User-initiated catalog check transport only. No boot/background fetch,
 * no pair-download action, persistence, queue, activation or UI here.
 * The caller must be a future serialized model manager; it will supply
 * an actual private retained receipt and actual device ABI/app version.
 */
internal class ModelCatalogClient internal constructor(
    private val connectivity: () -> ConnectivityManager?
) {
    constructor(context: Context) : this({ context.getSystemService(ConnectivityManager::class.java) })

    sealed interface CheckResult {
        data object NoTrustedKey : CheckResult
        data object WifiRequired : CheckResult
        data object NoPublishedCatalog : CheckResult
        data object Unavailable : CheckResult
        data object CleanupPending : CheckResult
        data class Admission(val admission: VerifiedModelOffer.Admission) : CheckResult
    }
    private class WifiUnavailable : IOException("Validated unmetered Wi-Fi required")

    companion object {
        private const val DEADLINE_MS = 180_000L
        private const val PAIR_DEADLINE_MS = 300_000L
        private const val DRAIN_MS = 2_000L
        // One process-wide owner. The detached worker is not cancelled merely
        // by a timeout of its caller; actual close/worker/callback settlement
        // is required before another operation can be admitted.
        private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val active = AtomicReference<ModelTransferOwner?>(null)
    }

    @android.annotation.SuppressLint("WrongConstant")
    private fun strictWifi(capabilities: NetworkCapabilities): Boolean {
        // The Android 35 public hasTransport checks valid transport IDs and
        // returns false for invalid IDs. getTransportTypes is @SystemApi,
        // so do not use hidden API/reflection. Probe the complete current
        // transport bit range, including future/hidden test transport IDs.
        // Any OEM exception is caught by caller and fails closed.
        val transports = (0..31).filter { capabilities.hasTransport(it) }.toSet()
        return StrictModelWifi.admits(transports, NetworkCapabilities.TRANSPORT_WIFI,
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
    }

    private fun wifi(manager: ConnectivityManager): Network {
        val network = manager.activeNetwork ?: throw WifiUnavailable()
        val capabilities = manager.getNetworkCapabilities(network) ?: throw WifiUnavailable()
        if (!strictWifi(capabilities)) throw WifiUnavailable()
        return network
    }

    private fun acquire(): ModelTransferOwner? {
        val previous = active.get()
        if (previous != null) {
            if (!previous.canRelease() || !active.compareAndSet(previous, null)) return null
        }
        val owner = ModelTransferOwner { action -> workers.launch { action() } }
        return if (active.compareAndSet(null, owner)) owner else null
    }

    private suspend fun drain(owner: ModelTransferOwner): Boolean = withContext(NonCancellable) {
        // Poll only the actual owner, not Job cancellation as a proxy.
        // A timed-out socket/worker may ignore disconnect. No late result
        // is accepted, and the active owner stays retained in that case.
        val deadline = SystemClock.elapsedRealtime() + DRAIN_MS
        while (!owner.settled() && SystemClock.elapsedRealtime() < deadline) delay(20)
        owner.settled()
    }

    private suspend fun <T> runOwned(deadlineMs: Long, cleanupPending: T, unavailable: T,
        wifiRequired: T, work: (ModelTransferOwner, Long) -> T): T {
        currentCoroutineContext().ensureActive()
        val owner = acquire() ?: return cleanupPending
        val deadline = SystemClock.elapsedRealtime() + deadlineMs
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancel: CancellationException) {
            // Nothing has been dispatched or acquired beyond the empty
            // owner; settle that exact owner without launching a worker.
            owner.stop(ModelTransferOwner.StopReason.CANCELLED)
            owner.workerDone()
            owner.callerDone()
            if (owner.canRelease()) active.compareAndSet(owner, null)
            throw cancel
        }
        val worker = workers.async {
            try { work(owner, deadline) }
            finally { owner.workerDone() }
        }
        try {
            val result = withTimeoutOrNull(deadlineMs) { worker.await() }
            if (result == null || SystemClock.elapsedRealtime() >= deadline) {
                owner.stop(ModelTransferOwner.StopReason.DEADLINE)
                return if (drain(owner)) unavailable else cleanupPending
            }
            if (!owner.settled()) {
                owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
                if (!drain(owner)) return cleanupPending
            }
            if (!owner.canAccept()) {
                return if (owner.reason() == ModelTransferOwner.StopReason.ROUTE_LOST)
                    wifiRequired else unavailable
            }
            currentCoroutineContext().ensureActive()
            return if (SystemClock.elapsedRealtime() < deadline && owner.canAccept()) result
                else unavailable
        } catch (cancel: CancellationException) {
            owner.stop(ModelTransferOwner.StopReason.CANCELLED)
            drain(owner)
            throw cancel
        } catch (_: Exception) {
            owner.stop(ModelTransferOwner.StopReason.CANCELLED)
            return if (drain(owner)) unavailable else cleanupPending
        } finally {
            owner.callerDone()
            if (owner.canRelease()) active.compareAndSet(owner, null)
        }
    }

    suspend fun check(retained: ModelCatalogContract.Receipt?, installedVersionCode: Long, actualAbi: String): CheckResult {
        // No owner acquisition, network-manager lookup, worker or callback
        // registration while the current pinned model-key registry is empty.
        if (!ModelCatalogContract.trustConfigured()) return CheckResult.NoTrustedKey
        return runOwned<CheckResult>(DEADLINE_MS, CheckResult.CleanupPending, CheckResult.Unavailable,
            CheckResult.WifiRequired) { owner, deadline ->
            try {
                withOwnedWifi(owner, deadline) { network, guard ->
                    fun read(request: ModelTransferRequest): ByteArray {
                        val output = ByteArrayOutputStream()
                        ModelBoundedTransfer.execute(request, output, guard,
                            { uri -> openResponse(owner, network, uri, guard) })
                        return output.toByteArray()
                    }
                    val catalog = read(ModelTransferRequest.catalog())
                    val signature = read(ModelTransferRequest.signature())
                    guard()
                    val admission = VerifiedModelOffer.admit(catalog, signature, retained, installedVersionCode, actualAbi)
                    guard()
                    CheckResult.Admission(admission)
                }
            } catch (_: WifiUnavailable) {
                owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
                CheckResult.WifiRequired
            } catch (_: ModelBoundedTransfer.NoCatalog) {
                CheckResult.NoPublishedCatalog
            } catch (_: Exception) {
                CheckResult.Unavailable
            }
        }
    }

    sealed interface PairResult {
        data object NoTrustedKey : PairResult
        data object WifiRequired : PairResult
        data object Unavailable : PairResult
        data object CleanupPending : PairResult
        data object Prepared : PairResult
    }

    /**
     * Production-side exact pair operation, called by the private journal
     * controller only after explicit selection and durable IN_FLIGHT.
     * Only the controller's exact registered one-shot admission is usable;
     * arbitrary constructed tokens, raw receipts or renderer data cannot
     * acquire a pair transfer. No public UI/IPC or arbitrary opener/URI.
     */
    internal suspend fun preparePair(admission: ModelDownloadJournal.PairAdmission): PairResult {
        if (!ModelCatalogContract.trustConfigured()) return PairResult.NoTrustedKey
        currentCoroutineContext().ensureActive()
        val exact = ModelDownloadJournal.claimPairAdmission(admission) ?: return PairResult.Unavailable
        val context = exact.context
        val offer = exact.offer
        val matchingReceipt = exact.receipt
        if (offer.receipt != matchingReceipt) return PairResult.Unavailable
        return runOwned<PairResult>(PAIR_DEADLINE_MS, PairResult.CleanupPending, PairResult.Unavailable,
            PairResult.WifiRequired) { owner, deadline ->
            try {
                withOwnedWifi(owner, deadline) { network, guard ->
                    fun openExact(request: ModelTransferRequest): InputStream =
                        ModelBoundedTransfer.openPairStream(request, guard,
                            { uri -> openResponse(owner, network, uri, guard) })
                    // The store opens its fixed namespace and admits the
                    // transaction before either lazy network supplier runs.
                    // Both suppliers use the same selected Network and owner;
                    // the param response must close before the bin can open.
                    DownloadedPairStore.prepare(context, offer, matchingReceipt, guard,
                        { openExact(ModelTransferRequest.param(offer)) },
                        { openExact(ModelTransferRequest.bin(offer)) })
                    guard()
                    PairResult.Prepared
                }
            } catch (_: WifiUnavailable) {
                owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
                PairResult.WifiRequired
            } catch (_: DownloadedPairStore.CleanupPending) {
                PairResult.CleanupPending
            } catch (_: Exception) {
                PairResult.Unavailable
            }
        }
    }

    private fun <T> withOwnedWifi(owner: ModelTransferOwner, deadline: Long,
        work: (Network, () -> Unit) -> T): T {
        owner.guard()
        val manager = connectivity() ?: throw WifiUnavailable()
        val network = wifi(manager)
        fun guard() {
            owner.guard()
            val same = try { wifi(manager) == network } catch (_: WifiUnavailable) { false }
            if (!same) {
                owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
                throw WifiUnavailable()
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                owner.stop(ModelTransferOwner.StopReason.DEADLINE)
                throw IOException("Model transfer deadline")
            }
            owner.guard()
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(newNetwork: Network) {
                if (newNetwork != network) owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
            }
            override fun onLost(lost: Network) {
                if (lost == network) owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
            }
            override fun onCapabilitiesChanged(changed: Network, capabilities: NetworkCapabilities) {
                val admitted = try { changed == network && strictWifi(capabilities) }
                    catch (_: Exception) { false }
                if (!admitted) owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
            }
            override fun onBlockedStatusChanged(changed: Network, blocked: Boolean) {
                if (changed == network && blocked) owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
            }
        }
        guard()
        owner.beginCallback()
        val result = try {
            manager.registerDefaultNetworkCallback(callback)
            guard()
            work(network, ::guard)
        } finally {
            val confirmed = try { manager.unregisterNetworkCallback(callback); true }
                catch (_: Exception) { false }
            owner.endCallback(confirmed)
        }
        // Revalidate selected route after exact callback disposal and
        // before handing a successful result to the outer settlement fence.
        guard()
        return result
    }

    private fun openResponse(owner: ModelTransferOwner, network: Network, uri: URI,
        guard: () -> Unit): ModelBoundedTransfer.Response {
        guard()
        owner.beforeOpen()
        val connection = network.openConnection(uri.toURL()) as HttpURLConnection
        val token = try { owner.attach { connection.disconnect() } } catch (error: Throwable) {
            // Invariant failure after successful acquisition: close only
            // this exact object and keep the owner quarantined even if it
            // seems to close. Never silently clear or try another socket.
            owner.markUncertain()
            try { connection.disconnect() } catch (_: Throwable) { }
            throw error
        }
        try {
            guard()
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 15_000
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "ShelfPulse-Model-Catalog")
            guard()
            return object : ModelBoundedTransfer.Response {
                override val code get() = connection.responseCode
                override val headerFields: Map<String?, List<String>?> get() = connection.headerFields
                override fun body(): InputStream = connection.inputStream
                override fun close() {
                    check(owner.closeOnWorker(token)) { "Model connection close not settled" }
                }
            }
        } catch (error: Throwable) {
            owner.closeOnWorker(token)
            throw error
        }
    }
}
