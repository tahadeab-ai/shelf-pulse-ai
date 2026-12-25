package com.shelfpulse.ai.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ProductLookupResult(
    val barcode: String,
    val productName: String,
    val brand: String = "",
    val quantity: String = ""
)

/** Only confirmed product absence may be presented as "not found". */
internal class ProductNotFoundException : NoSuchElementException("Product not found on Open Food Facts")
internal class InvalidProductLookupResponse : IllegalStateException("Invalid Open Food Facts response")

object OpenFoodFactsClient {

    private const val BASE_URL = "https://world.openfoodfacts.org/api/v2/product"
    private const val USER_AGENT = "ShelfPulseAI/2.1 (Android)"
    private const val TIMEOUT_MS = 5000
    private const val MAX_MISSING_BODY_BYTES = 4096

    fun parseProductJson(barcode: String, jsonString: String): Result<ProductLookupResult> {
        return try {
            val root = JSONObject(jsonString)
            // Do not coerce missing, fractional or unexpected status values into
            // a definite product-absence claim.
            val status = root.opt("status")
            if (status == 0) return Result.failure(
                if (confirmedMissing(barcode, root)) ProductNotFoundException() else InvalidProductLookupResponse()
            )
            if (status != 1) return Result.failure(InvalidProductLookupResponse())
            val productObj = root.optJSONObject("product")
                ?: return Result.failure(InvalidProductLookupResponse())

            val name = productObj.optString("product_name", "").ifBlank {
                productObj.optString("product_name_en", "").ifBlank { "Unknown Product" }
            }
            val brand = productObj.optString("brands", "")
            val quantity = productObj.optString("quantity", "")

            Result.success(
                ProductLookupResult(
                    barcode = barcode,
                    productName = name,
                    brand = brand,
                    quantity = quantity
                )
            )
        } catch (_: Exception) {
            Result.failure(InvalidProductLookupResponse())
        }
    }

    suspend fun lookupProduct(barcode: String): Result<ProductLookupResult> = withContext(Dispatchers.IO) {
        val trimmed = barcode.trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty barcode"))
        }

        val urlString = "$BASE_URL/$trimmed.json?fields=product_name,brands,quantity"
        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlString)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
                // No product_type override: never treat redirected errors as absence.
                instanceFollowRedirects = false
            }

            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                return@withContext Result.failure(classifyHttpFailure(connection, url, trimmed, responseCode))
            }

            val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
            parseProductJson(trimmed, responseBody)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }
    private fun normalizedMissingCode(code: String): String? {
        if (code.length !in 1..14 || code.any { it !in '0'..'9' }) return null
        val digits = code.trimStart('0')
        return when (digits.length) {
            in 0..7 -> digits.padStart(8, '0')
            in 9..12 -> digits.padStart(13, '0')
            else -> digits
        }
    }

    // OFF v2 uses status=0 for invalid codes and different product types too.
    private fun confirmedMissing(barcode: String, body: JSONObject): Boolean {
        val expected = normalizedMissingCode(barcode) ?: return false
        val returned = body.opt("code") as? String ?: return false
        return body.opt("status") == 0 &&
            body.opt("status_verbose") == "product not found" &&
            normalizedMissingCode(returned) == expected &&
            (body.opt("product") == null || body.opt("product") == JSONObject.NULL)
    }

    /** OFF v2 sends 404 for both missing products and other negative outcomes.
     * Confirm only the exact missing-product envelope for this direct request.
     */
    internal fun classifyHttpFailure(
        connection: HttpURLConnection, requestedUrl: URL, barcode: String, status: Int
    ): Exception {
        val unavailable = RuntimeException("HTTP $status from Open Food Facts")
        if (status != 404 || connection.instanceFollowRedirects ||
            barcode.length !in 1..14 || barcode.any { it !in '0'..'9' }) return unavailable
        val expectedUrl = "$BASE_URL/$barcode.json?fields=product_name,brands,quantity"
        if (requestedUrl.toExternalForm() != expectedUrl ||
            connection.url.toExternalForm() != expectedUrl) return unavailable
        return try {
            if (connection.contentLengthLong > MAX_MISSING_BODY_BYTES) return unavailable
            val started = System.nanoTime()
            val bytes = ByteArrayOutputStream()
            val stream = connection.errorStream ?: return unavailable
            stream.use { input ->
                val buffer = ByteArray(1024)
                while (true) {
                    if (System.nanoTime() - started >= TIMEOUT_MS * 1_000_000L) return unavailable
                    val read = input.read(buffer, 0, minOf(buffer.size, MAX_MISSING_BODY_BYTES - bytes.size() + 1))
                    if (System.nanoTime() - started >= TIMEOUT_MS * 1_000_000L) return unavailable
                    if (read < 0) break
                    if (read > MAX_MISSING_BODY_BYTES - bytes.size()) return unavailable
                    bytes.write(buffer, 0, read)
                }
            }
            val body = JSONObject(bytes.toString(Charsets.UTF_8.name()))
            if (confirmedMissing(barcode, body)) ProductNotFoundException() else unavailable
        } catch (_: Exception) {
            unavailable
        }
    }
}
