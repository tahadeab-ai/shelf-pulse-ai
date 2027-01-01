package com.shelfpulse.ai.modeldownload

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelCatalogTransportTest {
    private class Reply(
        override val code: Int = 200,
        location: String? = null,
        encoding: String? = null,
        contentLength: Long = -1,
        private val payload: ByteArray = byteArrayOf(1, 2, 3),
        raw: Map<String?, List<String>?>? = null,
        private val onHeaders: () -> Unit = {},
        private val onBody: () -> Unit = {},
        private val failBodyClose: Boolean = false,
        private val failResponseClose: Boolean = false
    ) : ModelBoundedTransfer.Response {
        private val headers: Map<String?, List<String>?> = raw ?: buildMap {
            location?.let { put("Location", listOf(it)) }
            encoding?.let { put("Content-Encoding", listOf(it)) }
            if (contentLength != -1L) put("Content-Length", listOf(contentLength.toString()))
        }
        override val headerFields: Map<String?, List<String>?> get() {
            onHeaders()
            return headers
        }
        var bodyCalls = 0
        var bodyCloses = 0
        var closes = 0
        override fun body(): InputStream {
            bodyCalls++
            onBody()
            return object : ByteArrayInputStream(payload) {
                override fun close() {
                    bodyCloses++
                    if (failBodyClose) throw java.io.IOException("Synthetic body close failure")
                    super.close()
                }
            }
        }
        override fun close() {
            closes++
            if (failResponseClose) throw java.io.IOException("Synthetic response close failure")
        }
    }
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected transfer rejection") } catch (_: Exception) {}
    }

    @Test fun noPinnedModelKeyNeverTouchesConnectivityOrHttp() = runBlocking {
        assertFalse(ModelCatalogContract.trustConfigured())
        var lookups = 0
        val client = ModelCatalogClient {
            lookups++
            error("No model key must mean no network-manager lookup")
        }
        assertEquals(ModelCatalogClient.CheckResult.NoTrustedKey,
            client.check(null, 16, "arm64-v8a"))
        assertEquals(0, lookups)
    }

    @Test fun exactCatalogAndSignatureRequestsUseOneBoundedBody() {
        for (request in listOf(ModelTransferRequest.catalog(), ModelTransferRequest.signature())) {
            val reply = Reply(contentLength = 3)
            val output = ByteArrayOutputStream()
            var opens = 0
            val transferred = ModelBoundedTransfer.execute(request, output, {}, open = { uri ->
                opens++
                assertEquals(request.initial, uri)
                reply
            })
            assertEquals(3L, transferred)
            assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
            assertEquals(1, reply.bodyCalls)
            assertEquals(1, reply.bodyCloses)
            assertEquals(1, reply.closes)
            assertEquals(1, opens)
        }
        assertEquals(ModelCatalogContract.MAX_CATALOG.toLong(), ModelTransferRequest.catalog().limit)
        assertEquals(ModelCatalogContract.MAX_SIGNATURE.toLong(), ModelTransferRequest.signature().limit)
    }

    @Test fun redirectIsOneOwnerPathToTerminalCdnAndNoRedirectBody() {
        val request = ModelTransferRequest.catalog()
        val cdn = URI("https://release-assets.githubusercontent.com/github-production-release-asset-123/abc?token=synthetic")
        val redirect = Reply(code = 302, location = cdn.toString())
        val terminal = Reply(contentLength = 3, encoding = "identity")
        val observed = mutableListOf<URI>()
        val output = ByteArrayOutputStream()
        ModelBoundedTransfer.execute(request, output, {}, open = { uri ->
            observed.add(uri)
            if (uri == request.initial) redirect else terminal
        })
        assertEquals(listOf(request.initial, cdn), observed)
        assertEquals(0, redirect.bodyCalls)
        assertEquals(0, redirect.bodyCloses)
        assertEquals(1, redirect.closes)
        assertEquals(1, terminal.bodyCalls)
        assertEquals(1, terminal.bodyCloses)
        assertEquals(1, terminal.closes)
        val badRedirect = Reply(code = 302, location = "https://other.invalid/weights")
        var opens = 0
        reject {
            ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, open = {
                opens++
                badRedirect
            })
        }
        assertEquals(1, opens)
        assertEquals(0, badRedirect.bodyCalls)
        assertEquals(1, badRedirect.closes)
        val first = Reply(code = 302, location = cdn.toString())
        val second = Reply(code = 302, location = cdn.toString())
        opens = 0
        reject {
            ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, open = {
                opens++
                if (opens == 1) first else second
            })
        }
        assertEquals(2, opens)
        assertEquals(0, first.bodyCalls + second.bodyCalls)
        assertEquals(2, first.closes + second.closes)
    }

    @Test fun malformedEnvelopeRefusesBeforeReadingBodyAndNeverRetargets() {
        val request = ModelTransferRequest.catalog()
        val invalid = listOf(
            Reply(code = 401), Reply(code = 206), Reply(code = 500), Reply(encoding = "gzip"),
            Reply(contentLength = 0), Reply(contentLength = -2), Reply(contentLength = request.limit + 1)
        )
        for (reply in invalid) {
            reject { ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, { reply }) }
            assertEquals(0, reply.bodyCalls)
            assertEquals(1, reply.closes)
        }
        val absent = Reply(code = 404)
        try {
            ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, { absent })
            fail("Expected missing catalog")
        } catch (_: ModelBoundedTransfer.NoCatalog) {}
        assertEquals(0, absent.bodyCalls)
        assertEquals(1, absent.closes)
        val missingSignature = Reply(code = 404)
        reject { ModelBoundedTransfer.execute(ModelTransferRequest.signature(), ByteArrayOutputStream(), {}, { missingSignature }) }
        assertEquals(0, missingSignature.bodyCalls)
        assertEquals(1, missingSignature.closes)
    }

    @Test fun exactDigestLengthAndCancellationRejectPartialBytes() {
        val bytes = byteArrayOf(1, 2, 3)
        val expected = ModelCatalogContract.digest(bytes)
        fun copy(payload: ByteArray, digest: String?, length: Long, limit: Long = 3) =
            ModelBoundedTransfer.copyBody(ByteArrayInputStream(payload), ByteArrayOutputStream(), limit, digest, length, {})
        assertEquals(3L, copy(bytes, expected, 3))
        assertEquals(3L, copy(bytes, expected, -1))
        reject { copy(bytes, expected, 2) }
        reject { copy(bytes.copyOf(2), expected, -1) }
        reject { copy(byteArrayOf(1, 2, 4), expected, 3) }
        reject { copy(byteArrayOf(1, 2, 3, 4), expected, -1) }
        reject { copy(ByteArray(0), null, -1) }
        reject { copy(bytes, null, 2) }
        var cancelled = false
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                cancelled = true
                return count
            }
        }
        val out = ByteArrayOutputStream()
        try {
            ModelBoundedTransfer.copyBody(input, out, 3, expected, 3, {
                if (cancelled) throw CancellationException("synthetic cancellation")
            })
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertEquals(0, out.size())
    }

    @Test fun rawHeaderProjectionRejectsDuplicatesConflictsAndNoncanonicalLengthBeforeBody() {
        val request = ModelTransferRequest.catalog()
        val valid: List<Map<String?, List<String>?>> = listOf(
            mapOf(null to listOf("HTTP/1.1 200 OK"), "cOnTeNt-LeNgTh" to listOf("3"),
                "CONTENT-ENCODING" to listOf("identity")),
            mapOf("Transfer-Encoding" to listOf("chunked"))
        )
        for (headers in valid) {
            val reply = Reply(raw = headers)
            assertEquals(3L, ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, { reply }))
            assertEquals(1, reply.bodyCalls)
            assertEquals(1, reply.closes)
        }
        val invalid: List<Map<String?, List<String>?>> = listOf(
            mapOf("Content-Length" to listOf("3", "3")),
            mapOf("Content-Length" to listOf("3"), "content-length" to listOf("3")),
            mapOf("Content-Length" to listOf("3, 3")),
            mapOf("Content-Length" to listOf("03")),
            mapOf("Content-Length" to listOf(" 3")),
            mapOf("Content-Length" to listOf("-1")),
            mapOf("Content-Length" to listOf("3\r\n")),
            mapOf("Content-Length" to listOf("0")),
            mapOf("Content-Length" to listOf("3"), "Transfer-Encoding" to listOf("chunked")),
            mapOf("Transfer-Encoding" to listOf("gzip")),
            mapOf("Content-Encoding" to listOf("identity", "identity")),
            mapOf("Location" to listOf("https://other.invalid/")),
            mapOf("Location" to listOf("https://other.invalid/", "https://other.invalid/")),
            mapOf("X-Too-Large" to listOf("x".repeat(8193)))
        )
        for (headers in invalid) {
            val reply = Reply(raw = headers)
            reject { ModelBoundedTransfer.execute(request, ByteArrayOutputStream(), {}, { reply }) }
            assertEquals(0, reply.bodyCalls)
            assertEquals(1, reply.closes)
        }
    }

    @Test fun routeGuardAfterHeadersPreventsBodyOpen() {
        var blocked = false
        val reply = Reply(contentLength = 3, onHeaders = { blocked = true })
        reject {
            ModelBoundedTransfer.execute(ModelTransferRequest.catalog(), ByteArrayOutputStream(),
                { check(!blocked) }, { reply })
        }
        assertEquals(0, reply.bodyCalls)
        assertEquals(1, reply.closes)
    }

    @Test fun strictWifiRejectsMixedVpnMeteredAndUnknownRoutes() {
        fun accepts(transports: Set<Int> = setOf(1), validated: Boolean = true,
            unmetered: Boolean = true, notVpn: Boolean = true, internet: Boolean = true) =
            StrictModelWifi.admits(transports, 1, validated, unmetered, notVpn, internet)
        assertTrue(accepts())
        for (transports in listOf(emptySet(), setOf(0), setOf(1, 0), setOf(1, 4), setOf(1, 31))) {
            assertFalse(accepts(transports))
        }
        assertFalse(accepts(validated = false))
        assertFalse(accepts(unmetered = false))
        assertFalse(accepts(notVpn = false))
        assertFalse(accepts(internet = false))
    }

    @Test fun ownerLateCompletionStopAndDisconnectDrainRemainSeparate() {
        val queued = mutableListOf<() -> Unit>()
        var closes = 0
        val owner = ModelTransferOwner { queued.add(it) }
        owner.beginCallback()
        owner.beforeOpen()
        val token = owner.attach { closes++ }
        owner.stop(ModelTransferOwner.StopReason.ROUTE_LOST)
        owner.stop(ModelTransferOwner.StopReason.DEADLINE)
        assertEquals(ModelTransferOwner.StopReason.ROUTE_LOST, owner.reason())
        assertFalse(owner.permitted())
        assertEquals(1, queued.size)
        assertFalse(owner.closeOnWorker(token))
        owner.workerDone()
        owner.callerDone()
        owner.endCallback(true)
        assertFalse(owner.canAccept())
        assertFalse(owner.settled())
        assertFalse(owner.canRelease())
        queued.single().invoke()
        assertEquals(1, closes)
        assertTrue(owner.settled())
        assertTrue(owner.canRelease())
        assertFalse(owner.canAccept())
        assertFalse(owner.closeOnWorker(ModelTransferOwner.Connection(ModelTransferOwner { queued.add(it) }) { fail("Foreign close") }))
        assertEquals(1, closes)
    }

    @Test fun normalAndLateAcquiredConnectionAndUnknownCleanupAreDistinct() {
        val queued = mutableListOf<() -> Unit>()
        var closes = 0
        val normal = ModelTransferOwner { queued.add(it) }
        normal.beginCallback()
        normal.beforeOpen()
        val token = normal.attach { closes++ }
        assertTrue(normal.closeOnWorker(token))
        assertTrue(normal.closeOnWorker(token))
        normal.endCallback(true)
        normal.workerDone()
        assertTrue(normal.canAccept())
        assertFalse(normal.canRelease())
        normal.callerDone()
        assertTrue(normal.canRelease())
        assertEquals(1, closes)
        val late = ModelTransferOwner { queued.add(it) }
        late.beforeOpen()
        late.stop(ModelTransferOwner.StopReason.CANCELLED)
        late.attach { closes++ }
        reject { late.guard() }
        late.workerDone()
        late.callerDone()
        assertFalse(late.canRelease())
        queued.single().invoke()
        assertTrue(late.canRelease())
        assertFalse(late.canAccept())
        assertEquals(2, closes)
        val unknown = ModelTransferOwner { queued.add(it) }
        unknown.beginCallback()
        val unknownToken = unknown.attach { error("Synthetic unknown disconnect") }
        assertFalse(unknown.closeOnWorker(unknownToken))
        unknown.endCallback(false)
        unknown.workerDone()
        unknown.callerDone()
        assertFalse(unknown.settled())
        assertFalse(unknown.canRelease())
        assertFalse(unknown.canAccept())
        reject { unknown.beforeOpen() }
    }

    @Test fun pairMediaLengthAndAuthorityGateRejectBeforeOpeningUnboundBody() {
        val valid = ModelBoundedTransfer.projectHeaders(mapOf(
            "Content-Type" to listOf("application/octet-stream"), "Content-Length" to listOf("3")))
        ModelBoundedTransfer.validatePairHeaders(valid, 3)
        ModelBoundedTransfer.validatePairHeaders(ModelBoundedTransfer.projectHeaders(mapOf(
            "content-type" to listOf("APPLICATION/OCTET-STREAM"), "Transfer-Encoding" to listOf("chunked"))), 3)
        reject { ModelBoundedTransfer.validatePairHeaders(valid, 4) }
        reject { ModelBoundedTransfer.validatePairHeaders(ModelBoundedTransfer.projectHeaders(mapOf(
            "Content-Type" to listOf("text/plain"))), 3) }
        reject { ModelBoundedTransfer.validatePairHeaders(ModelBoundedTransfer.projectHeaders(emptyMap()), 3) }
        reject { ModelBoundedTransfer.projectHeaders(mapOf(
            "Content-Type" to listOf("application/octet-stream"),
            "content-type" to listOf("application/octet-stream"))) }
        var opens = 0
        reject {
            ModelBoundedTransfer.openPairStream(ModelTransferRequest.catalog(), {}, {
                opens++
                Reply(contentLength = 3)
            })
        }
        assertEquals(0, opens)
    }

    @Test fun lateRouteLossAfterBodyAcquisitionClosesExactResponseWithoutBytes() {
        var lost = false
        val reply = Reply(contentLength = 3, onBody = { lost = true })
        val out = ByteArrayOutputStream()
        reject {
            ModelBoundedTransfer.execute(ModelTransferRequest.catalog(), out,
                { check(!lost) }, { reply })
        }
        assertEquals(1, reply.bodyCalls)
        assertEquals(1, reply.bodyCloses)
        assertEquals(1, reply.closes)
        assertEquals(0, out.size())
    }

    @Test fun bodyOrResponseCloseFailureNeverReturnsSuccessAndBothClosuresAreAttemptedOnce() {
        for (reply in listOf(Reply(contentLength = 3, failBodyClose = true),
            Reply(contentLength = 3, failResponseClose = true))) {
            var opens = 0
            reject {
                ModelBoundedTransfer.execute(ModelTransferRequest.catalog(), ByteArrayOutputStream(), {}, {
                    opens++
                    reply
                })
            }
            assertEquals(1, opens)
            assertEquals(1, reply.bodyCalls)
            assertEquals(1, reply.bodyCloses)
            assertEquals(1, reply.closes)
        }
    }
}
