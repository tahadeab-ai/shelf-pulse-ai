package com.shelfpulse.ai.modeldownload

import java.net.URI
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import com.shelfpulse.ai.update.ReleaseContract

/**
 * Separate canonical model catalog contract. The APK update feed and its
 * signer are not trusted model issuers. No actual model key is provisioned,
 * no offer can be admitted by this source, and no network/UI/storage action
 * is wired here. Later owner-reviewed key provisioning is a separate gate.
 */
internal object ModelCatalogContract {
    const val REPO = "tahadeab-ai/shelf-pulse-ai"
    const val APP = "com.shelfpulse.ai"
    const val CATALOG_TAG = "model-catalog-v1"
    const val CATALOG_FILE = "model-catalog.json"
    const val SIGNATURE_FILE = "model-catalog.sig"
    const val MODEL_ID = "retail-facing-v1"
    const val FORMAT = "ncnn-pair-v1"
    const val ENGINE = "ncnn-20261020-retail-xywh-objectness-v1"
    const val ABI = "arm64-v8a"
    const val PARAM_FILE = "model.ncnn.param"
    const val BIN_FILE = "model.ncnn.bin"
    const val MAX_CATALOG = 4096
    const val MAX_PARAM = 1024L * 1024L
    const val MAX_BIN = 32L * 1024L * 1024L
    const val MAX_SIGNATURE = 512
    private val semver = Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")
    private val sha256 = Regex("[0-9a-f]{64}")
    private val positive = Regex("[1-9][0-9]{0,17}")
    private val token = Regex("[A-Za-z0-9._:-]{1,128}")

    // Model-specific owner public keys only. No APK key reuse, user input,
    // remote key discovery, test key, or fallback. Values are canonical DER
    // SubjectPublicKeyInfo encoded in Base64; keys are DER SHA-256.
    private val pinnedKeys: Map<String, String> = emptyMap()

    fun trustConfigured(): Boolean = pinnedKeys.isNotEmpty()
    fun catalogUrl(): URI = tagged(CATALOG_TAG, CATALOG_FILE)
    fun signatureUrl(): URI = tagged(CATALOG_TAG, SIGNATURE_FILE)

    private val commonFields = listOf("schemaVersion", "applicationId", "catalogRevision", "state", "signerKeySha256")
    private val offerFields = listOf("modelId", "modelVersion", "format", "engine", "abi", "minAppVersionCode",
        "paramSize", "paramSha256", "binSize", "binSha256", "rightsEvidenceSha256", "qualificationEvidenceSha256")
    private val numericFields = setOf("schemaVersion", "catalogRevision", "minAppVersionCode", "paramSize", "binSize")

    // Parsed data is untrusted. It contains no URL/capability and never
    // indicates that bytes, rights or engine compatibility were validated.
    internal data class Parsed(
        val revision: Long,
        val keySha256: String,
        val model: ModelDescriptor?
    )
    internal data class ModelDescriptor(
        val version: String,
        val minAppVersionCode: Long,
        val paramSize: Long,
        val paramSha256: String,
        val binSize: Long,
        val binSha256: String,
        val rightsEvidenceSha256: String,
        val qualificationEvidenceSha256: String
    )

    // Canonical flat ASCII JSON, exactly the documented field order,
    // no escapes or free text, no whitespace except one trailing LF. A
    // deliberately small format is straightforward for release tooling to
    // sign byte-for-byte; it has no duplicate/coercion/nesting ambiguities.
    fun parse(bytes: ByteArray): Parsed {
        require(bytes.size in 1..MAX_CATALOG)
        require(bytes.all { (it.toInt() and 255) in 0x20..0x7e || it == 10.toByte() })
        val raw = bytes.toString(Charsets.US_ASCII)
        require(raw.startsWith("{") && raw.endsWith("}\n") &&
            raw.count { it == '\n' } == 1)
        val members = raw.substring(1, raw.length - 2).split(',')
        require(members.size == commonFields.size || members.size == commonFields.size + offerFields.size)
        val fields = if (members.size == commonFields.size) commonFields else commonFields + offerFields
        val values = members.zip(fields).associate { (member, field) ->
            val prefix = "\"$field\":"
            require(member.startsWith(prefix))
            val encoded = member.removePrefix(prefix)
            val value = if (field in numericFields) {
                require(positive.matches(encoded))
                encoded
            } else {
                require(encoded.startsWith('"') && encoded.endsWith('"'))
                val content = encoded.substring(1, encoded.length - 1)
                require(token.matches(content))
                content
            }
            field to value
        }
        fun s(field: String) = values.getValue(field)
        fun n(field: String) = s(field).toLong()
        fun hash(field: String): String = s(field).also {
            require(sha256.matches(it) && it.any { c -> c != '0' })
        }
        require(n("schemaVersion") == 1L && s("applicationId") == APP)
        val revision = n("catalogRevision")
        val key = hash("signerKeySha256")
        if (fields == commonFields) {
            require(s("state") == "empty")
            return Parsed(revision, key, null)
        }
        require(s("state") == "qualified" && s("modelId") == MODEL_ID &&
            semver.matches(s("modelVersion")) && s("format") == FORMAT &&
            s("engine") == ENGINE && s("abi") == ABI)
        require(n("minAppVersionCode") in 1..Int.MAX_VALUE.toLong())
        require(n("paramSize") in 1..MAX_PARAM && n("binSize") in 1..MAX_BIN)
        return Parsed(revision, key, ModelDescriptor(s("modelVersion"), n("minAppVersionCode"),
            n("paramSize"), hash("paramSha256"), n("binSize"), hash("binSha256"),
            hash("rightsEvidenceSha256"), hash("qualificationEvidenceSha256")))
    }

    fun digest(bytes: ByteArray): String = ReleaseContract.sha(bytes)

    // Primitive independently unit tested with ephemeral synthetic keys.
    // It returns a Boolean, never a production offer or trust grant.
    fun signatureMatches(bytes: ByteArray, signature: ByteArray, key: PublicKey): Boolean {
        return try {
            if (bytes.size !in 1..MAX_CATALOG || signature.size !in 1..MAX_SIGNATURE ||
                key !is RSAPublicKey || key.modulus.bitLength() !in 3072..4096 ||
                signature.size != (key.modulus.bitLength() + 7) / 8) return false
            Signature.getInstance("SHA256withRSA").run {
                initVerify(key)
                update(bytes)
                verify(signature)
            }
        } catch (_: Exception) { false }
    }

    internal data class Receipt(val revision: Long, val catalogSha256: String)
    internal enum class Revision { NEW, EXACT_CURRENT, REJECTED }
    fun revision(candidate: Receipt, retained: Receipt?): Revision {
        fun valid(receipt: Receipt) = receipt.revision in 1..999_999_999_999_999_999L &&
            sha256.matches(receipt.catalogSha256) && receipt.catalogSha256.any { it != '0' }
        if (!valid(candidate) || (retained != null && !valid(retained))) return Revision.REJECTED
        if (retained == null || candidate.revision > retained.revision) return Revision.NEW
        if (candidate == retained) return Revision.EXACT_CURRENT
        return Revision.REJECTED
    }

    // Null = no independently provisioned trusted model key. A malformed
    // configured key also fails closed. Never load keys from feed/network.
    internal fun trustedKey(keySha256: String): PublicKey? {
        val encoded = pinnedKeys[keySha256] ?: return null
        return try {
            val der = Base64.getDecoder().decode(encoded)
            if (der.size !in 1..1024 || digest(der) != keySha256) return null
            val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
            if (key !is RSAPublicKey || key.modulus.bitLength() !in 3072..4096 ||
                !key.encoded.contentEquals(der)) return null
            key
        } catch (_: Exception) { null }
    }

    private fun tagged(tag: String, filename: String): URI {
        val catalog = tag == CATALOG_TAG && filename in setOf(CATALOG_FILE, SIGNATURE_FILE)
        val model = tag.startsWith("detector-v") && semver.matches(tag.removePrefix("detector-v")) &&
            filename in setOf(PARAM_FILE, BIN_FILE)
        require(catalog || model)
        return URI("https://github.com/$REPO/releases/download/$tag/$filename")
    }

    // For future transport: only an exact pinned initial URL may redirect
    // once to the GitHub release CDN. No terminal redirect, other host,
    // userinfo, fragment, insecure port, encoded traversal, or arbitrary
    // GitHub path. The transport must additionally enforce signed size/digest.
    internal fun terminalRedirect(initial: URI, from: URI, location: String): URI {
        require(initial == from && initial.scheme == "https" && initial.host == "github.com" &&
            initial.userInfo == null && initial.fragment == null && initial.rawQuery == null && initial.port == -1)
        val prefix = "/$REPO/releases/download/"
        require(initial.rawPath.startsWith(prefix))
        val parts = initial.rawPath.removePrefix(prefix).split('/')
        require(parts.size == 2 && initial == tagged(parts[0], parts[1]))
        require(location.length in 1..8192)
        val to = from.resolve(location)
        require(to.scheme == "https" && to.host == "release-assets.githubusercontent.com" &&
            to.userInfo == null && to.fragment == null && to.port in listOf(-1, 443))
        require(to.rawPath.startsWith("/github-production-release-asset-") &&
            !to.rawPath.contains("..") && !to.rawPath.contains('%') && !to.rawPath.contains('\\'))
        return to
    }
}

// The incoming transport arrays are mutable and may be reused by their
// owner. Capture each exactly once at the admission boundary, then expose
// neither array. Parse, signature, and SHA receipt all bind these same bytes.
internal class CapturedModelCatalog private constructor(
    private val catalog: ByteArray,
    private val signature: ByteArray
) {
    fun parse(): ModelCatalogContract.Parsed = ModelCatalogContract.parse(catalog)
    fun signatureMatches(key: PublicKey): Boolean =
        ModelCatalogContract.signatureMatches(catalog, signature, key)
    fun digest(): String = ModelCatalogContract.digest(catalog)

    companion object {
        fun capture(catalog: ByteArray, signature: ByteArray): CapturedModelCatalog {
            require(catalog.size in 1..ModelCatalogContract.MAX_CATALOG &&
                signature.size in 1..ModelCatalogContract.MAX_SIGNATURE)
            return CapturedModelCatalog(catalog.copyOf(), signature.copyOf())
        }
    }
}

// A verified offer is still NOT a prepared pair, an engine-ready state,
// or an authorization to download automatically. Its constructor is sealed;
// no parsed descriptor/trust injection can independently create one.
internal class VerifiedModelOffer private constructor(
    val descriptor: ModelCatalogContract.ModelDescriptor,
    val receipt: ModelCatalogContract.Receipt,
    val paramUrl: URI,
    val binUrl: URI
) {
    internal sealed interface Admission {
        data object NoTrustedModelKey : Admission
        data object Rejected : Admission
        data object Current : Admission
        data class Empty(val receipt: ModelCatalogContract.Receipt) : Admission
        data class Incompatible(val receipt: ModelCatalogContract.Receipt) : Admission
        data class Available(val offer: VerifiedModelOffer) : Admission
    }

    companion object {
        private fun assetUri(version: String, filename: String): URI =
            URI("https://github.com/${ModelCatalogContract.REPO}/releases/download/detector-v$version/$filename")

        // The retained receipt must come from the future serialized private
        // catalog journal, not UI or remote input. Persist a NEW receipt
        // before any transfer; exact CURRENT is not a new offer or action.
        // No network or persistence here.
        fun admit(bytes: ByteArray, signature: ByteArray,
            retained: ModelCatalogContract.Receipt?, installedVersionCode: Long, actualAbi: String): Admission {
            if (!ModelCatalogContract.trustConfigured()) return Admission.NoTrustedModelKey
            return try {
                if (installedVersionCode !in 1..Int.MAX_VALUE.toLong()) return Admission.Rejected
                val snapshot = CapturedModelCatalog.capture(bytes, signature)
                val parsed = snapshot.parse()
                val key = ModelCatalogContract.trustedKey(parsed.keySha256) ?: return Admission.Rejected
                if (!snapshot.signatureMatches(key)) return Admission.Rejected
                val receipt = ModelCatalogContract.Receipt(parsed.revision, snapshot.digest())
                when (ModelCatalogContract.revision(receipt, retained)) {
                    ModelCatalogContract.Revision.REJECTED -> return Admission.Rejected
                    ModelCatalogContract.Revision.EXACT_CURRENT -> return Admission.Current
                    ModelCatalogContract.Revision.NEW -> Unit
                }
                val model = parsed.model ?: return Admission.Empty(receipt)
                if (installedVersionCode < model.minAppVersionCode || actualAbi != ModelCatalogContract.ABI)
                    return Admission.Incompatible(receipt)
                Admission.Available(VerifiedModelOffer(model, receipt,
                    assetUri(model.version, ModelCatalogContract.PARAM_FILE),
                    assetUri(model.version, ModelCatalogContract.BIN_FILE)))
            } catch (_: Exception) { Admission.Rejected }
        }
    }
}
