package com.shelfpulse.ai.modeldownload

import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature

class ModelCatalogContractTest {
    private val keyId = "a".repeat(64)
    private val paramHash = "b".repeat(64)
    private val binHash = "c".repeat(64)
    private val rights = "d".repeat(64)
    private val evidence = "e".repeat(64)

    private fun common(state: String, key: String = keyId, revision: Long = 1) =
        "\"schemaVersion\":1,\"applicationId\":\"com.shelfpulse.ai\",\"catalogRevision\":$revision," +
            "\"state\":\"$state\",\"signerKeySha256\":\"$key\""
    private fun empty(key: String = keyId) = "{${common("empty", key)}}\n"
    private fun qualified(key: String = keyId) =
        "{${common("qualified", key)},\"modelId\":\"retail-facing-v1\",\"modelVersion\":\"1.0.0\"," +
            "\"format\":\"ncnn-pair-v1\",\"engine\":\"ncnn-20261020-retail-xywh-objectness-v1\"," +
            "\"abi\":\"arm64-v8a\",\"minAppVersionCode\":16,\"paramSize\":12,\"paramSha256\":\"$paramHash\"," +
            "\"binSize\":34,\"binSha256\":\"$binHash\",\"rightsEvidenceSha256\":\"$rights\"," +
            "\"qualificationEvidenceSha256\":\"$evidence\"}\n"
    private fun parse(raw: String) = ModelCatalogContract.parse(raw.toByteArray(Charsets.US_ASCII))
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: Exception) { }
    }

    @Test fun exactCanonicalEmptyAndQualifiedAreOnlyUntrustedDescriptors() {
        val none = parse(empty())
        assertEquals(1L, none.revision)
        assertEquals(keyId, none.keySha256)
        assertNull(none.model)
        val offer = requireNotNull(parse(qualified()).model)
        assertEquals("1.0.0", offer.version)
        assertEquals(16L, offer.minAppVersionCode)
        assertEquals(12L, offer.paramSize)
        assertEquals(paramHash, offer.paramSha256)
        assertEquals(34L, offer.binSize)
        assertEquals(binHash, offer.binSha256)
        assertEquals(rights, offer.rightsEvidenceSha256)
        assertEquals(evidence, offer.qualificationEvidenceSha256)
        assertFalse(ModelCatalogContract.trustConfigured())
        assertNull(ModelCatalogContract.trustedKey(keyId))
        assertEquals(VerifiedModelOffer.Admission.NoTrustedModelKey,
            VerifiedModelOffer.admit(qualified().toByteArray(), ByteArray(384), null, 16, "arm64-v8a"))
        assertEquals(VerifiedModelOffer.Admission.NoTrustedModelKey,
            VerifiedModelOffer.admit(empty().toByteArray(), ByteArray(384), null, 16, "arm64-v8a"))
    }

    @Test fun noncanonicalUnknownOrIncompatibleDescriptorsAreRefused() {
        val raw = qualified()
        listOf(
            raw.trimEnd(),
            raw.replaceFirst("{", "{ "),
            raw.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":01"),
            raw.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":2"),
            raw.replaceFirst("\"catalogRevision\":1", "\"catalogRevision\":0"),
            raw.replaceFirst("\"catalogRevision\":1", "\"catalogRevision\":1000000000000000000"),
            raw.replaceFirst("\"catalogRevision\":1", "\"catalogRevision\":\"1\""),
            raw.replaceFirst("\"applicationId\":\"com.shelfpulse.ai\"", "\"applicationId\":\"other.app\""),
            raw.replaceFirst("\"state\":\"qualified\"", "\"state\":\"empty\""),
            raw.replaceFirst("\"modelId\":\"retail-facing-v1\"", "\"modelId\":\"other\""),
            raw.replaceFirst("\"modelVersion\":\"1.0.0\"", "\"modelVersion\":\"../1.0.0\""),
            raw.replaceFirst("\"modelVersion\":\"1.0.0\"", "\"modelVersion\":\"01.0.0\""),
            raw.replaceFirst("\"format\":\"ncnn-pair-v1\"", "\"format\":\"tflite\""),
            raw.replaceFirst("\"engine\":\"ncnn-20261020-retail-xywh-objectness-v1\"", "\"engine\":\"unknown\""),
            raw.replaceFirst("\"abi\":\"arm64-v8a\"", "\"abi\":\"x86_64\""),
            raw.replaceFirst("\"minAppVersionCode\":16", "\"minAppVersionCode\":2147483648"),
            raw.replaceFirst("\"paramSize\":12", "\"paramSize\":1048577"),
            raw.replaceFirst("\"binSize\":34", "\"binSize\":33554433"),
            raw.replaceFirst(paramHash, "0".repeat(64)),
            raw.replaceFirst(binHash, "C".repeat(64)),
            raw.replaceFirst(rights, "0".repeat(64)),
            raw.replaceFirst(evidence, "x".repeat(64)),
            raw.replaceFirst("\"paramSize\":12", "\"paramSize\":12,\"paramSize\":12"),
            raw.replaceFirst("\"paramSize\":12", "\"url\":\"other\",\"paramSize\":12"),
            raw.replaceFirst("\"paramSize\":12,\"paramSha256\":\"$paramHash\"", "\"paramSha256\":\"$paramHash\",\"paramSize\":12"),
            raw.replaceFirst("\"paramSize\":12", "\"paramSize\":[12]"),
            raw.replaceFirst("\"paramSha256\":\"$paramHash\"", "\"paramSha256\":\"\\u0062${paramHash.drop(1)}\""),
            raw.replaceFirst("\"paramSize\":12", "\"paramSize\":12\n"),
            empty().replaceFirst("\"state\":\"empty\"", "\"state\":\"qualified\"")
        ).forEach { malformed -> reject { parse(malformed) } }
        reject { ModelCatalogContract.parse(ByteArray(ModelCatalogContract.MAX_CATALOG + 1)) }
        reject { ModelCatalogContract.parse(byteArrayOf(0xff.toByte(), 0x0a)) }
    }

    @Test fun detachedSignaturePrimitiveBindsExactBytesWithoutProvisioningTrust() {
        // Ephemeral, nonpersisted test-only key. Never a model issuer or
        // APK signing key. No production key is generated/provisioned.
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val bytes = qualified(ModelCatalogContract.digest(pair.public.encoded)).toByteArray(Charsets.US_ASCII)
        val signed = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(bytes)
            sign()
        }
        assertTrue(ModelCatalogContract.signatureMatches(bytes, signed, pair.public))
        assertFalse(ModelCatalogContract.signatureMatches(bytes.clone().also { it[20] = (it[20].toInt() xor 1).toByte() }, signed, pair.public))
        assertFalse(ModelCatalogContract.signatureMatches(bytes, signed.clone().also { it[2] = (it[2].toInt() xor 1).toByte() }, pair.public))
        assertFalse(ModelCatalogContract.signatureMatches(bytes, signed.copyOf(signed.size - 1), pair.public))
        assertFalse(ModelCatalogContract.trustConfigured())
        assertNull(ModelCatalogContract.trustedKey(ModelCatalogContract.digest(pair.public.encoded)))
        // A cryptographically valid but not pinned signature cannot admit
        // arbitrary owner, remote or test key as a production model.
        assertEquals(VerifiedModelOffer.Admission.NoTrustedModelKey,
            VerifiedModelOffer.admit(bytes, signed, null, 16, "arm64-v8a"))
        // Deterministic ownership test: transport reuses both caller arrays
        // after capture. The same sealed snapshot must still parse, verify,
        // and fingerprint the originally signed bytes, without timing luck.
        val expectedDigest = ModelCatalogContract.digest(bytes)
        val snapshot = CapturedModelCatalog.capture(bytes, signed)
        bytes.fill(0)
        signed.fill(0)
        assertEquals(expectedDigest, snapshot.digest())
        assertEquals(ModelCatalogContract.digest(pair.public.encoded), snapshot.parse().keySha256)
        assertTrue(snapshot.signatureMatches(pair.public))
        assertFalse(ModelCatalogContract.signatureMatches(bytes, signed, pair.public))
        reject { CapturedModelCatalog.capture(ByteArray(0), ByteArray(384)) }
        reject { CapturedModelCatalog.capture(ByteArray(1), ByteArray(ModelCatalogContract.MAX_SIGNATURE + 1)) }
    }

    @Test fun revisionRejectsRollbackAndSameRevisionEquivocation() {
        val a = ModelCatalogContract.Receipt(8, "a".repeat(64))
        val next = ModelCatalogContract.Receipt(9, "b".repeat(64))
        assertEquals(ModelCatalogContract.Revision.NEW, ModelCatalogContract.revision(a, null))
        assertEquals(ModelCatalogContract.Revision.EXACT_CURRENT, ModelCatalogContract.revision(a, a))
        assertEquals(ModelCatalogContract.Revision.NEW, ModelCatalogContract.revision(next, a))
        assertEquals(ModelCatalogContract.Revision.REJECTED, ModelCatalogContract.revision(a, next))
        assertEquals(ModelCatalogContract.Revision.REJECTED, ModelCatalogContract.revision(next.copy(revision = 8), a))
        assertEquals(ModelCatalogContract.Revision.REJECTED, ModelCatalogContract.revision(next, a.copy(revision = 0)))
        assertEquals(ModelCatalogContract.Revision.REJECTED, ModelCatalogContract.revision(next.copy(catalogSha256 = "0".repeat(64)), null))
    }

    @Test fun exactOwnerCatalogRedirectOnlyToDedicatedReleaseCdn() {
        val catalog = ModelCatalogContract.catalogUrl()
        assertEquals("https://github.com/tahadeab-ai/shelf-pulse-ai/releases/download/model-catalog-v1/model-catalog.json", catalog.toString())
        val sig = ModelCatalogContract.signatureUrl()
        assertEquals("https://github.com/tahadeab-ai/shelf-pulse-ai/releases/download/model-catalog-v1/model-catalog.sig", sig.toString())
        val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset-123/abc?token=synthetic"
        assertEquals(URI(cdn), ModelCatalogContract.terminalRedirect(catalog, catalog, cdn))
        assertEquals(URI(cdn), ModelCatalogContract.terminalRedirect(sig, sig, cdn))
        listOf(
            cdn.replace("https:", "http:"),
            cdn.replace("release-assets.githubusercontent.com", "other.example"),
            cdn.replace("release-assets.githubusercontent.com", "release-assets.githubusercontent.com.evil.example"),
            cdn.replace("release-assets.githubusercontent.com", "user@release-assets.githubusercontent.com"),
            cdn.replace("release-assets.githubusercontent.com", "release-assets.githubusercontent.com:444"),
            cdn.replace("/abc?", "/%2e%2e/abc?"),
            cdn.replace("/abc?", "/../abc?"),
            "$cdn#fragment",
            "https://github.com/tahadeab-ai/shelf-pulse-ai/releases/download/detector-v1.0.0/model.ncnn.bin"
        ).forEach { target -> reject { ModelCatalogContract.terminalRedirect(catalog, catalog, target) } }
        reject { ModelCatalogContract.terminalRedirect(catalog, URI(cdn), cdn) }
        val foreign = URI(catalog.toString().replace("tahadeab-ai", "foreign"))
        reject { ModelCatalogContract.terminalRedirect(foreign, foreign, cdn) }
        val arbitrary = URI(catalog.toString().replace("/model-catalog-v1/", "/arbitrary/"))
        reject { ModelCatalogContract.terminalRedirect(arbitrary, arbitrary, cdn) }
        val fixedFuturePair = URI("https://github.com/tahadeab-ai/shelf-pulse-ai/releases/download/detector-v1.0.0/model.ncnn.param")
        assertEquals(URI(cdn), ModelCatalogContract.terminalRedirect(fixedFuturePair, fixedFuturePair, cdn))
    }
}
