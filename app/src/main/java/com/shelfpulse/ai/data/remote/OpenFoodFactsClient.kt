package com.shelfpulse.ai.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

data class ProductLookupResult(
    val barcode: String,
    val productName: String,
    val brand: String = "",
    val quantity: String = ""
)

internal enum class LookupFailureReason { INVALID_BARCODE, BUSY, UNAVAILABLE, INVALID_RESPONSE }

internal class ProductLookupFailure(val reason: LookupFailureReason) :
    IllegalStateException("Open Food Facts lookup: ${reason.name}")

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
                return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))
            val root = JSONObject(jsonString)
            val status = root.optInt("status", -1)
            if (status == 0) return Result.failure(NoSuchElementException("Product not found"))
            if (status != 1) return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))
            val product = root.optJSONObject("product")
                ?: return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))
            val expected = normalizedRemoteCode(original)
            fun matchingCode(obj: JSONObject): Boolean {
                val code = obj.opt("code") as? String ?: return false
                // Server code must be numeric, not whitespace or an encoded path.
                return code == code.trim() && normalizedRemoteCode(code) == expected
            }
            if (!matchingCode(root) || !matchingCode(product))
                return Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))

            fun field(key: String): String {
                val raw = product.opt(key)
                if (raw == null || raw == JSONObject.NULL) return ""
                if (raw !is String || raw.length > MAX_FIELD_CHARS ||
                    raw.any { it.isISOControl() && it != '\n' && it != '\t' })
                    throw ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE)
                return raw
            }
            val name = field("product_name").ifBlank {
                field("product_name_en").ifBlank { "Unknown Product" }
            }
            Result.success(ProductLookupResult(original, name, field("brands"), field("quantity")))
        } catch (_: Exception) {
            Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))
        }
    }

    suspend fun lookupProduct(barcode: String): Result<ProductLookupResult> = transport.lookup(barcode)
}

/**
 * One physical request at a time, including an invalidated UI ticket whose
 * blocking I/O has not returned yet. Do not enqueue retries or follow redirects.
 * The factory is injectable only for offline transport tests.
 */
internal class OpenFoodFactsTransport(
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    private val admission = Semaphore(1)
    private val timeoutMs = 5000
    private val bodyBudgetNanos = TimeUnit.SECONDS.toNanos(10)

    suspend fun lookup(barcode: String): Result<ProductLookupResult> = withContext(Dispatchers.IO) {
        val trimmed = OpenFoodFactsClient.onlineBarcode(barcode)
            ?: return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_BARCODE))
        if (!admission.tryAcquire())
            return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.BUSY))
        var connection: HttpURLConnection? = null
        try {
            ensureActive()
            // Only validated ASCII digits may enter the fixed path.
            val url = URL("https://world.openfoodfacts.org/api/v2/product/$trimmed.json" +
                "?fields=code,product_name,product_name_en,brands,quantity")
            val active = open(url)
            connection = active
            active.apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "ShelfPulseAI/2.1 (Android)")
                setRequestProperty("Accept", "application/json")
                instanceFollowRedirects = false
                useCaches = false
            }
            val response = active.responseCode
            ensureActive()
            if (response == 404) return@withContext Result.failure(NoSuchElementException("Product not found"))
            if (response !in 200..299)
                return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
            val limit = OpenFoodFactsClient.MAX_BODY_BYTES
            if (active.contentLengthLong > limit)
                return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))

            val started = System.nanoTime()
            val bytes = ByteArrayOutputStream()
            active.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    ensureActive()
                    if (System.nanoTime() - started >= bodyBudgetNanos)
                        return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
                    val count = input.read(buffer, 0, minOf(buffer.size, limit - bytes.size() + 1))
                    ensureActive()
                    if (System.nanoTime() - started >= bodyBudgetNanos)
                        return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
                    if (count < 0) break
                    if (count > limit - bytes.size())
                        return@withContext Result.failure(ProductLookupFailure(LookupFailureReason.INVALID_RESPONSE))
                    bytes.write(buffer, 0, count)
                }
            }
            OpenFoodFactsClient.parseProductJson(trimmed, bytes.toString(Charsets.UTF_8.name()))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not disclose raw URL, SKU, response, or network exception.
            Result.failure(ProductLookupFailure(LookupFailureReason.UNAVAILABLE))
        } finally {
            try { runCatching { connection?.disconnect() } } finally { admission.release() }
        }
    }
}
