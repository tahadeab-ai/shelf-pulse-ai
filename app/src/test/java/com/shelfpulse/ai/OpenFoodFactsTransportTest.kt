package com.shelfpulse.ai

import com.google.common.truth.Truth.assertThat
import com.shelfpulse.ai.data.remote.LookupFailureReason
import com.shelfpulse.ai.data.remote.OpenFoodFactsClient
import com.shelfpulse.ai.data.remote.OpenFoodFactsTransport
import com.shelfpulse.ai.data.remote.ProductLookupFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

class OpenFoodFactsTransportTest {
    private val code = "034000470693"
    private val actual = "0034000470693"
    private val valid = """{"status":1,"code":"$actual","product":{"code":"$actual","product_name":"Example"}}""".toByteArray()

    private class FakeConnection(
        url: URL,
        private val response: Int = 200,
        private val body: InputStream = ByteArrayInputStream(byteArrayOf()),
        private val length: Long = -1L,
        private val errorBody: InputStream? = null,
        private val onDisconnect: () -> Unit = {}
    ) : HttpURLConnection(url) {
        var disconnected = false
        var bodyOpened = false
        override fun connect() {}
        override fun disconnect() { disconnected = true; onDisconnect() }
        override fun usingProxy() = false
        override fun getResponseCode() = response
        override fun getContentLengthLong() = length
        override fun getInputStream(): InputStream { bodyOpened = true; return body }
        override fun getErrorStream(): InputStream? = errorBody
        override fun getHeaderField(name: String?): String? =
            if (name == "Location") "https://example.invalid/untrusted" else null
    }

    private fun reason(result: Result<*>): LookupFailureReason =
        (result.exceptionOrNull() as ProductLookupFailure).reason

    @Test
    fun nonBarcodeLocalSkusNeverOpenNetwork() = runBlocking {
        val opens = AtomicInteger()
        val transport = OpenFoodFactsTransport { url -> opens.incrementAndGet(); FakeConnection(url) }
        for (sku in listOf("PRIVATE-123", "123?fields=all", "123/../456", "123#fragment", "%31", "١٢٣",
            "1".repeat(15), " ", "12 34", "https://example.invalid")) {
            assertThat(reason(transport.lookup(sku))).isEqualTo(LookupFailureReason.INVALID_BARCODE)
        }
        assertThat(opens.get()).isEqualTo(0)
    }

    @Test
    fun requestsOnlyFixedHttpsEndpointAndVerifiedFields() = runBlocking {
        lateinit var conn: FakeConnection
        val transport = OpenFoodFactsTransport { url ->
            assertThat(url.toExternalForm()).isEqualTo("https://world.openfoodfacts.org/api/v2/product/$code.json" +
                "?fields=code,product_name,product_name_en,brands,quantity")
            FakeConnection(url, body = ByteArrayInputStream(valid)).also { conn = it }
        }
        val result = transport.lookup(code).getOrThrow()
        assertThat(result.barcode).isEqualTo(code)
        assertThat(conn.instanceFollowRedirects).isFalse()
        assertThat(conn.requestMethod).isEqualTo("GET")
        assertThat(conn.disconnected).isTrue()
    }

    @Test
    fun redirectAndOversizedBodyDiscardedWithoutExposingResponse() = runBlocking {
        lateinit var conn: FakeConnection
        val redirect = OpenFoodFactsTransport { url -> FakeConnection(url, response = 302).also { conn = it } }
        assertThat(reason(redirect.lookup(code))).isEqualTo(LookupFailureReason.UNAVAILABLE)
        assertThat(conn.instanceFollowRedirects).isFalse()
        assertThat(conn.bodyOpened).isFalse()
        assertThat(conn.disconnected).isTrue()
        val missingHttp = OpenFoodFactsTransport { url ->
            FakeConnection(url, response = 404).also { conn = it }
        }
        // A generic HTTP 404 is not a parsed, confirmed product absence.
        assertThat(reason(missingHttp.lookup(code))).isEqualTo(LookupFailureReason.UNAVAILABLE)
        assertThat(conn.bodyOpened).isFalse()
        val tooLarge = OpenFoodFactsClient.MAX_BODY_BYTES + 1
        val announced = OpenFoodFactsTransport { url ->
            FakeConnection(url, length = tooLarge.toLong()).also { conn = it }
        }
        assertThat(reason(announced.lookup(code))).isEqualTo(LookupFailureReason.INVALID_RESPONSE)
        assertThat(conn.bodyOpened).isFalse()
        val streamed = OpenFoodFactsTransport { url ->
            FakeConnection(url, body = ByteArrayInputStream(ByteArray(tooLarge))).also { conn = it }
        }
        assertThat(reason(streamed.lookup(code))).isEqualTo(LookupFailureReason.INVALID_RESPONSE)
        assertThat(conn.disconnected).isTrue()
        Unit
    }

    @Test
    fun cancelledLogicalTicketCannotAdmitSecondPhysicalRequestUntilDrained() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val transport = OpenFoodFactsTransport { url ->
            val call = opens.incrementAndGet()
            val stream = if (call == 1) object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return -1
                }
            } else ByteArrayInputStream(valid)
            FakeConnection(url, body = stream)
        }
        val first = async(Dispatchers.Default) { transport.lookup(code) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            first.cancel()
            assertThat(reason(transport.lookup(code))).isEqualTo(LookupFailureReason.BUSY)
            assertThat(opens.get()).isEqualTo(1)
        } finally {
            release.countDown()
            first.cancelAndJoin()
        }
        val afterDrain = withTimeout(3000L) {
            var result = transport.lookup(code)
            while (result.exceptionOrNull() is ProductLookupFailure &&
                reason(result) == LookupFailureReason.BUSY) {
                delay(10)
                result = transport.lookup(code)
            }
            result
        }
        assertThat(afterDrain.getOrThrow().barcode).isEqualTo(code)
        assertThat(opens.get()).isEqualTo(2)
        Unit
    }

    @Test
    fun logicalDeadlineReturnsWhilePartial404ReadStillBlocked() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val abort = CountDownLatch(1)
        val opens = AtomicInteger()
        val transport = OpenFoodFactsTransport(timeoutMs = 400L) { url ->
            if (opens.incrementAndGet() == 1) {
                val slow = object : InputStream() {
                    override fun read(): Int = error("bulk reader required")
                    var first = true
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (first) { first = false; buffer[offset] = '{'.code.toByte(); return 1 }
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return -1
                    }
                }
                FakeConnection(url, response = 404, errorBody = slow, onDisconnect = { abort.countDown() })
            } else FakeConnection(url, body = ByteArrayInputStream(valid))
        }
        val first = async(Dispatchers.Default) { transport.lookup(code) }
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            val result = withTimeout(2000L) { first.await() }
            assertThat(reason(result)).isEqualTo(LookupFailureReason.UNAVAILABLE)
            assertThat(release.count).isEqualTo(1L)
            assertThat(abort.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(reason(transport.lookup(code))).isEqualTo(LookupFailureReason.BUSY)
            assertThat(opens.get()).isEqualTo(1)
        } finally {
            release.countDown()
            first.cancelAndJoin()
        }
        val afterDrain = withTimeout(3000L) {
            var result = transport.lookup(code)
            while (result.exceptionOrNull() is ProductLookupFailure &&
                reason(result) == LookupFailureReason.BUSY) {
                delay(10)
                result = transport.lookup(code)
            }
            result
        }
        assertThat(afterDrain.getOrThrow().barcode).isEqualTo(code)
        assertThat(opens.get()).isEqualTo(2)
    }

    @Test
    fun rawNetworkExceptionNeverSurfaces() = runBlocking {
        val transport = OpenFoodFactsTransport { throw java.io.IOException("private input server detail") }
        val error = transport.lookup(code).exceptionOrNull()
        assertThat(error).isInstanceOf(ProductLookupFailure::class.java)
        assertThat(error?.message).doesNotContain("private input")
    }
}
