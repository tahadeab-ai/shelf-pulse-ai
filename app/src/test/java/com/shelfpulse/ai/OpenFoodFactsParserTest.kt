package com.shelfpulse.ai

import com.google.common.truth.Truth.assertThat
import com.shelfpulse.ai.data.remote.OpenFoodFactsClient
import com.shelfpulse.ai.data.remote.ProductNotFoundException
import com.shelfpulse.ai.data.remote.InvalidProductLookupResponse
import org.junit.Test

class OpenFoodFactsParserTest {

    @Test
    fun parseProductJson_validProduct_returnsSuccess() {
        val barcode = "3017620422003"
        val json = """
            {
                "status": 1,
                "status_verbose": "product found",
                "code": "3017620422003",
                "product": {
                    "code": "3017620422003",
                    "product_name": "Nutella Hazelnut Spread",
                    "brands": "Ferrero",
                    "quantity": "400 g"
                }
            }
        """.trimIndent()

        val result = OpenFoodFactsClient.parseProductJson(barcode, json)

        assertThat(result.isSuccess).isTrue()
        val product = result.getOrThrow()
        assertThat(product.barcode).isEqualTo(barcode)
        assertThat(product.productName).isEqualTo("Nutella Hazelnut Spread")
        assertThat(product.brand).isEqualTo("Ferrero")
        assertThat(product.quantity).isEqualTo("400 g")
    }

    @Test
    fun parseProductJson_fallbackToEnglishNameWhenProductNameBlank() {
        val barcode = "5449000000996"
        val json = """
            {
                "status": 1,
                "code": "5449000000996",
                "product": {
                    "code": "5449000000996",
                    "product_name": "",
                    "product_name_en": "Coca-Cola Original Taste",
                    "brands": "Coca-Cola",
                    "quantity": "330 ml"
                }
            }
        """.trimIndent()

        val result = OpenFoodFactsClient.parseProductJson(barcode, json)

        assertThat(result.isSuccess).isTrue()
        val product = result.getOrThrow()
        assertThat(product.productName).isEqualTo("Coca-Cola Original Taste")
        assertThat(product.brand).isEqualTo("Coca-Cola")
    }

    @Test
    fun parseProductJson_productNotFoundStatusZero_returnsFailure() {
        val barcode = "0000000000000"
        val json = """
            {
                "status": 0,
                "status_verbose": "product not found",
                "code": "0000000000000"
            }
        """.trimIndent()

        val result = OpenFoodFactsClient.parseProductJson(barcode, json)

        assertThat(result.isFailure).isTrue()
        val exception = result.exceptionOrNull()
        assertThat(exception).isInstanceOf(ProductNotFoundException::class.java)
        assertThat(exception?.message).contains("Product not found")
    }

    @Test
    fun parseProductJson_missingProductObject_returnsFailure() {
        val barcode = "1234567890123"
        val json = """
            {
                "status": 1,
                "code": "1234567890123"
            }
        """.trimIndent()

        val result = OpenFoodFactsClient.parseProductJson(barcode, json)

        assertThat(result.isFailure).isTrue()
        val exception = result.exceptionOrNull()
        assertThat(exception).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun parseProductJson_malformedJson_returnsFailure() {
        val barcode = "9876543210987"
        val json = "{ bad json string: "

        val result = OpenFoodFactsClient.parseProductJson(barcode, json)

        assertThat(result.isFailure).isTrue()
    }

    @Test
    fun responseCodeMustMatchActualProductAndRequestIdentity() {
        val code = "3017620422003"
        val template = { root: String, product: String ->
            """{"status":1,"code":"$root","product":{"code":"$product","product_name":"Example"}}"""
        }
        assertThat(OpenFoodFactsClient.parseProductJson(code, template(code, "5449000000996")).isFailure).isTrue()
        assertThat(OpenFoodFactsClient.parseProductJson(code, template("5449000000996", code)).isFailure).isTrue()
        assertThat(OpenFoodFactsClient.parseProductJson(code,
            """{"status":1,"code":"$code","product":{"product_name":"Example"}}""").isFailure).isTrue()
        assertThat(OpenFoodFactsClient.parseProductJson(code,
            """{"status":1,"product":{"code":"$code","product_name":"Example"}}""").isFailure).isTrue()
    }

    @Test
    fun remoteLeadingZeroNormalizationDoesNotRewriteLocalSku() {
        // Official OFF example, and its equivalently zero-prefixed EAN-14.
        val actual = "0034000470693"
        val response = """{"status":1,"code":"$actual","product":{"code":"$actual","product_name":"Example"}}"""
        for (original in listOf("034000470693", actual, "00034000470693")) {
            assertThat(OpenFoodFactsClient.parseProductJson(original, response).getOrThrow().barcode).isEqualTo(original)
        }
        val shortResponse = """{"status":1,"code":"01234567","product":{"code":"01234567","product_name":"Example"}}"""
        assertThat(OpenFoodFactsClient.parseProductJson("1234567", shortResponse).getOrThrow().barcode).isEqualTo("1234567")
        assertThat(OpenFoodFactsClient.parseProductJson("12345678", shortResponse).isFailure).isTrue()
    }

    @Test
    fun officialNumericNormalizationWidthsAndMaximumAdmission() {
        for (width in 1..7) {
            val input = "1".repeat(width)
            assertThat(OpenFoodFactsClient.normalizedRemoteCode(input)).isEqualTo(input.padStart(8, '0'))
        }
        for (width in 9..12) {
            val input = "1".repeat(width)
            assertThat(OpenFoodFactsClient.normalizedRemoteCode(input)).isEqualTo(input.padStart(13, '0'))
        }
        assertThat(OpenFoodFactsClient.normalizedRemoteCode("12345678")).isEqualTo("12345678")
        assertThat(OpenFoodFactsClient.normalizedRemoteCode("1234567890123")).isEqualTo("1234567890123")
        assertThat(OpenFoodFactsClient.normalizedRemoteCode("12345678901234")).isEqualTo("12345678901234")
        assertThat(OpenFoodFactsClient.normalizedRemoteCode("123456789012345")).isNull()
        assertThat(OpenFoodFactsClient.normalizedRemoteCode("0".repeat(15))).isNull()
    }

    @Test
    fun oversizedMetadataAndTypedCodeRejected() {
        val code = "3017620422003"
        val longName = "a".repeat(513)
        assertThat(OpenFoodFactsClient.parseProductJson(code,
            """{"status":1,"code":"$code","product":{"code":"$code","product_name":"$longName"}}""").isFailure).isTrue()
        assertThat(OpenFoodFactsClient.parseProductJson(code,
            """{"status":1,"code":"$code","product":{"code":$code,"product_name":"Example"}}""").isFailure).isTrue()
    }
    @Test
    fun onlyExplicitZeroStatusMeansNotFound() {
        val code = "3017620422003"
        for (response in listOf("{}", """{"status":-1}""", """{"status":2}""",
            """{"status":0.5}""", """{"status":"0"}""", """{"status":1}""", """{"status":0}""",
            """{"status":0,"code":"$code","status_verbose":"no code or invalid code"}""",
            """{"status":0,"code":"$code","status_verbose":"product found with a different product type: beauty"}""",
            """{"status":0,"code":"1234567890123","status_verbose":"product not found"}""", "{broken")) {
            assertThat(OpenFoodFactsClient.parseProductJson(code, response).exceptionOrNull())
                .isInstanceOf(InvalidProductLookupResponse::class.java)
        }
        assertThat(OpenFoodFactsClient.parseProductJson(code, """{"status":0,"code":"$code","status_verbose":"product not found"}""").exceptionOrNull())
            .isInstanceOf(ProductNotFoundException::class.java)
    }
}
