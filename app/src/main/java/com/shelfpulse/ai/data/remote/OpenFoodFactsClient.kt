package com.shelfpulse.ai.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

data class ProductLookupResult(
    val barcode: String,
    val productName: String,
    val brand: String = "",
    val quantity: String = ""
)

internal enum class LookupFailureReason { INVALID_BARCODE, BUSY, UNAVAILABLE, INVALID_RESPONSE }

internal open class ProductLookupFailure(val reason: LookupFailureReason) :
    IllegalStateException("Open Food Facts lookup: ${reason.name}")

/** Only an explicit integral status zero is confirmed product absence. */
internal class ProductNotFoundException : NoSuchElementException("Product not found on Open Food Facts")
internal class InvalidProductLookupResponse : ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE)

object OpenFoodFactsClient {
    private val transport = OpenFoodFactsTransport()

    internal fun onlineBarcode(barcode: String): String? =
        barcode.trim().takeIf { it.length in 1..14 && it.all { digit -> digit in '0'..'9' } }

    // OFF stores short numeric codes padded to 8 or 13 digits. This is
    // for comparing remote identity only; the local SKU is never rewritten.
    internal fun normalizedRemoteCode(barcode: String): String? {
        val digits = onlineBarcode(barcode)?.trimStart('0') ?: return null
        return when (digits.length) {
            in 0..7 -> digits.padStart(8, '0')
            in 9..12 -> digits.padStart(13, '0')
            else -> digits
        }
    }

    internal const val MAX_BODY_BYTES = 64 * 1024
    private const val MAX_FIELD_CHARS = 512

    fun parseProductJson(barcode: String, jsonString: String): Result<ProductLookupResult> {
        val original = onlineBarcode(barcode)
            ?: return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_BARCODE))
        return try {
            if (jsonString.length > MAX_BODY_BYTES)
                return Result.failure(InvalidProductLookupResponse())
            val root = JSONObject(jsonString)
            val status = root.opt("status")
            if (status == 0) return Result.failure(
                if (confirmedMissing(original, root)) ProductNotFoundException() else InvalidProductLookupResponse()
            )
            if (status != 1) return Result.failure(InvalidProductLookupResponse())
            val product = root.optJSONObject("product")
                ?: return Result.failure(InvalidProductLookupResponse())
            val expected = normalizedRemoteCode(original)
            fun matchingCode(obj: JSONObject): Boolean {
                val code = obj.opt("code") as? String ?: return false
                // Server code must be numeric, not whitespace or an encoded path.
                return code == code.trim() && normalizedRemoteCode(code) == expected
            }
            if (!matchingCode(root) || !matchingCode(product))
                return Result.failure(InvalidProductLookupResponse())

            fun field(key: String): String {
                val raw = product.opt(key)
                if (raw == null || raw == JSONObject.NULL) return ""
                if (raw !is String || raw.length > MAX_FIELD_CHARS ||
                    raw.any { it.isISOControl() && it != '\n' && it != '\t' })
                    throw InvalidProductLookupResponse()
                return raw
            }
            val name = field("product_name").ifBlank {
                field("product_name_en").ifBlank { "Unknown Product" }
            }
            Result.success(ProductLookupResult(original, name, field("brands"), field("quantity")))
        } catch (_: Exception) {
            Result.failure(InvalidProductLookupResponse())
        }
    }

    private fun confirmedMissing(barcode: String, body: JSONObject): Boolean {
        val expected = normalizedRemoteCode(barcode) ?: return false
        val returned = body.opt("code") as? String ?: return false
        return body.opt("status") == 0 && body.opt("status_verbose") == "product not found" &&
            returned == returned.trim() && normalizedRemoteCode(returned) == expected &&
            (body.opt("product") == null || body.opt("product") == JSONObject.NULL)
    }

    internal fun requestUrl(barcode: String): URL =
        URL("https://world.openfoodfacts.org/api/v2/product/$barcode.json?fields=code,product_name,product_name_en,brands,quantity")

    internal fun classifyHttpFailure(connection: HttpURLConnection, requestedUrl: URL, barcode: String,
        status: Int, active: () -> Boolean = { true }): Exception {
        val unavailable = ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
        if (status != 404 || connection.instanceFollowRedirects || onlineBarcode(barcode) != barcode ||
            connection.url.toExternalForm() != requestUrl(barcode).toExternalForm() ||
            requestedUrl.toExternalForm() != requestUrl(barcode).toExternalForm()) return unavailable
        return try {
            if (connection.contentLengthLong > 4096) return unavailable
            val stream = connection.errorStream ?: return unavailable
            val bytes = stream.use { readBounded(it, 4096, active) }
            if (confirmedMissing(barcode, JSONObject(bytes.toString(Charsets.UTF_8.name()))))
                ProductNotFoundException() else unavailable
        } catch (_: Exception) { unavailable }
    }

    suspend fun lookupProduct(barcode: String): Result<ProductLookupResult> = transport.lookup(barcode)
}


private fun readBounded(input: java.io.InputStream, limit: Int, active: () -> Boolean): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        if (!active()) throw ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
        val count = input.read(buffer, 0, minOf(buffer.size, limit - bytes.size() + 1))
        if (!active()) throw ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
        if (count < 0) return bytes.toByteArray()
        if (count > limit - bytes.size()) throw InvalidProductLookupResponse()
        bytes.write(buffer, 0, count)
    }
}

/**
 * Logical deadline is independent of blocking HTTP I/O. The physical admission
 * permit is held until the actual worker drains, even if cancellation/disconnect
 * cannot interrupt a device's network stack. No queued retries.
 */
internal class OpenFoodFactsTransport(
    private val timeoutMs: Long = 5000L,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    private val admission = Semaphore(1)
    // One best-effort asynchronous abort, no queue. Even if disconnect blocks,
    // the logical deadline and other application work do not wait for it.
    companion object {
        private val abortExecutor = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS,
            SynchronousQueue<Runnable>(), { runnable ->
                Thread(runnable, "off-lookup-abort").apply { isDaemon = true }
            })
    }

    suspend fun lookup(barcode: String): Result<ProductLookupResult> {
        val trimmed = OpenFoodFactsClient.onlineBarcode(barcode)
            ?: return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_BARCODE))
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Result<ProductLookupResult>> { continuation ->
                if (!admission.tryAcquire()) {
                    continuation.resume(Result.failure(ProductLookupFailure(LookupFailureReason.BUSY)))
                    return@suspendCancellableCoroutine
                }
                val connection = AtomicReference<HttpURLConnection?>()
                val aborted = AtomicBoolean(false)
                fun abort() {
                    val active = connection.get() ?: return
                    if (!aborted.compareAndSet(false, true)) return
                    try {
                        abortExecutor.execute { runCatching { active.disconnect() } }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // No queued or unbounded abort threads; the physical
                        // worker remains admitted and performs final cleanup.
                    }
                }
                continuation.invokeOnCancellation { abort() }
                try {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
                        val result = try {
                            if (!continuation.isActive) throw ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
                            val url = OpenFoodFactsClient.requestUrl(trimmed)
                            val active = open(url)
                            connection.set(active)
                            if (!continuation.isActive) {
                                abort()
                                throw ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
                            }
                            active.requestMethod = "GET"
                            active.connectTimeout = timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                            active.readTimeout = active.connectTimeout
                            active.setRequestProperty("User-Agent", "ShelfPulseAI/2.1 (Android)")
                            active.setRequestProperty("Accept", "application/json")
                            active.instanceFollowRedirects = false
                            active.useCaches = false
                            val response = active.responseCode
                            if (!continuation.isActive) throw ProductLookupFailure(LookupFailureReason.UNAVAILABLE)
                            if (active.url.toExternalForm() != url.toExternalForm())
                                throw InvalidProductLookupResponse()
                            if (response !in 200..299) {
                                Result.failure(OpenFoodFactsClient.classifyHttpFailure(active, url, trimmed, response) {
                                    continuation.isActive
                                })
                            } else {
                                val limit = OpenFoodFactsClient.MAX_BODY_BYTES
                                if (active.contentLengthLong > limit) throw InvalidProductLookupResponse()
                                val bytes = active.inputStream.use { readBounded(it, limit) { continuation.isActive } }
                                OpenFoodFactsClient.parseProductJson(trimmed, bytes.toString(Charsets.UTF_8.name()))
                            }
                        } catch (e: ProductLookupFailure) {
                            Result.failure(e)
                        } catch (_: Exception) {
                            Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
                        } finally {
                            try { runCatching { connection.get()?.disconnect() } } finally { admission.release() }
                        }
                        if (continuation.isActive) continuation.resume(result)
                    })
                } catch (_: Exception) {
                    admission.release()
                    if (continuation.isActive)
                        continuation.resume(Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE)))
                }
            }
        } ?: Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
    }
}
