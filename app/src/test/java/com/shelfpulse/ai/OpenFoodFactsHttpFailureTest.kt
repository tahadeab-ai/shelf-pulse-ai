package com.shelfpulse.ai

import com.google.common.truth.Truth.assertThat
import com.shelfpulse.ai.data.remote.OpenFoodFactsClient
import com.shelfpulse.ai.data.remote.ProductNotFoundException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Test

class OpenFoodFactsHttpFailureTest {
    private val code = "034000470693"
    private val actual = "0034000470693"
    private val request = URL("https://world.openfoodfacts.org/api/v2/product/$code.json?fields=code,product_name,product_name_en,brands,quantity")
    private val absent = """{"code":"$actual","status":0,"status_verbose":"product not found"}"""
    private class Fake(url: URL, val content: ByteArray?, val length: Long = -1) : HttpURLConnection(url) {
        var opened = false
        init { instanceFollowRedirects = false }
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getContentLengthLong() = length
        override fun getErrorStream(): InputStream? {
            opened = true
            return content?.let { ByteArrayInputStream(it) }
        }
    }

    @Test fun missing404RequiresExactIdentityAndReason() {
        val good = Fake(request, absent.toByteArray())
        assertThat(OpenFoodFactsClient.classifyHttpFailure(good, request, code, 404))
            .isInstanceOf(ProductNotFoundException::class.java)
        for (body in listOf("{}", """{"status":0}""", absent.replace(actual, "1234567890123"),
            absent.replace("product not found", "no code or invalid code"),
            absent.replace("product not found", "product found with a different product type: beauty"),
            absent.replace(":0,", ":0.5,"), absent.replace(":0,", """:"0","""),
            absent.dropLast(1), absent.dropLast(1) + ""","product":{}}""", "private server HTML")) {
            val failure = OpenFoodFactsClient.classifyHttpFailure(Fake(request, body.toByteArray()), request, code, 404)
            assertThat(failure).isNotInstanceOf(ProductNotFoundException::class.java)
            assertThat(failure.message).isEqualTo("Open Food Facts lookup: UNAVAILABLE")
        }
    }

    @Test fun redirectsNon404AndUnrelatedPathsNeverReadBody() {
        for (status in listOf(302, 503, 403)) {
            val conn = Fake(request, absent.toByteArray())
            assertThat(OpenFoodFactsClient.classifyHttpFailure(conn, request, code, status))
                .isNotInstanceOf(ProductNotFoundException::class.java)
            assertThat(conn.opened).isFalse()
        }
        for (url in listOf(URL("https://example.invalid/api/v2/product/$code.json"), URL("https://world.openfoodfacts.org/other"))) {
            val conn = Fake(url, absent.toByteArray())
            assertThat(OpenFoodFactsClient.classifyHttpFailure(conn, request, code, 404))
                .isNotInstanceOf(ProductNotFoundException::class.java)
            assertThat(conn.opened).isFalse()
        }
        val redirect = Fake(request, absent.toByteArray()).apply { instanceFollowRedirects = true }
        assertThat(OpenFoodFactsClient.classifyHttpFailure(redirect, request, code, 404))
            .isNotInstanceOf(ProductNotFoundException::class.java)
        assertThat(redirect.opened).isFalse()
    }

    @Test fun missingAndOversizedBodiesRemainUnavailable() {
        val oversized = (absent + " ".repeat(4096)).toByteArray()
        val cases = listOf(Fake(request, null), Fake(request, oversized, oversized.size.toLong()), Fake(request, oversized))
        for (conn in cases) {
            assertThat(OpenFoodFactsClient.classifyHttpFailure(conn, request, code, 404))
                .isNotInstanceOf(ProductNotFoundException::class.java)
        }
        assertThat(cases[1].opened).isFalse()
        assertThat(cases[2].opened).isTrue()
    }
}
