package com.shelfpulse.ai.update

import org.json.JSONTokener
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest

internal object ReleaseContract {
    const val APP = "com.shelfpulse.ai"
    const val REPO = "tahadeab-ai/shelf-pulse-ai"
    const val APK = "ShelfPulse-AI-arm64-v8a.apk"
    const val METADATA = "release.json"
    const val MAX_METADATA = 16_384
    const val MAX_APK = 134_217_728L
    const val LATEST = "https://github.com/$REPO/releases/latest/download/$METADATA"
    private val version = Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")
    private val hash = Regex("[0-9a-f]{64}")
    private val stringToken = Regex(""""(?:[^"\\\x00-\x1F]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*"""")
    private val numberToken = Regex("[1-9][0-9]{0,17}")
    private val fields = setOf("schemaVersion", "applicationId", "tag", "apkFilename", "versionCode",
        "versionName", "apkUrl", "sha256", "sizeBytes", "signerSha256", "changelog")

    data class Release(val versionCode: Long, val versionName: String, val tag: String,
        val apkUrl: String, val sha256: String, val sizeBytes: Long, val signerSha256: String,
        val changelog: String)

    fun tagged(tag: String, filename: String): String {
        require(tag.startsWith("v") && version.matches(tag.substring(1)))
        require(filename == APK || filename == METADATA)
        return "https://github.com/$REPO/releases/download/$tag/$filename"
    }

    // Strict flat JSON object: no duplicate/unknown fields, coercion, nesting,
    // comments, trailing tokens or non-JSON whitespace. Decode only validated
    // JSON string tokens with the platform's JSON implementation.
    fun parse(bytes: ByteArray): Release {
        require(bytes.size in 1..MAX_METADATA)
        val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        var pos = 0
        fun ws() { while (pos < raw.length && raw[pos] in " \t\r\n") pos++ }
        fun take(c: Char): Boolean { ws(); if (pos < raw.length && raw[pos] == c) { pos++; return true }; return false }
        fun token(regex: Regex): String {
            ws()
            val m = requireNotNull(regex.find(raw, pos))
            require(m.range.first == pos)
            pos = m.range.last + 1
            return m.value
        }
        fun string(): String = JSONTokener(token(stringToken)).nextValue() as String
        val values = mutableMapOf<String, Any>()
        require(take('{'))
        do {
            val k = string()
            require(k in fields && k !in values && take(':'))
            values[k] = if (k in setOf("schemaVersion", "versionCode", "sizeBytes"))
                token(numberToken).toLong() else string()
        } while (take(','))
        require(take('}')); ws(); require(pos == raw.length && values.keys == fields)
        fun s(k: String) = values.getValue(k) as String
        fun n(k: String) = values.getValue(k) as Long
        require(n("schemaVersion") == 1L && s("applicationId") == APP && s("apkFilename") == APK)
        require(version.matches(s("versionName")) && s("tag") == "v" + s("versionName"))
        require(s("apkUrl") == tagged(s("tag"), APK))
        require(n("versionCode") in 1..Int.MAX_VALUE.toLong() && n("sizeBytes") in 1..MAX_APK)
        require(hash.matches(s("sha256")) && hash.matches(s("signerSha256")))
        val notes = s("changelog")
        require(notes.length in 1..2000 && notes.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(notes) &&
            notes.none { it < ' ' && it !in "\n\t\r" || it in '\u007f'..'\u009f' ||
                it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
        return Release(n("versionCode"), s("versionName"), s("tag"), s("apkUrl"),
            s("sha256"), n("sizeBytes"), s("signerSha256"), notes)
    }

    // Metadata latest may redirect to the stable tagged metadata; APK must
    // start at its exact tagged URL. Only the dedicated GitHub release CDN
    // is allowed as a terminal host; never follow redirects from that CDN.
    fun redirect(from: URI, location: String, filename: String, tag: String?): URI {
        require(location.length in 1..8192 && from.host == "github.com")
        val to = from.resolve(location)
        require(to.scheme == "https" && to.userInfo == null && to.fragment == null &&
            to.port in listOf(-1, 443))
        if (to.host == "github.com") {
            require(tag == null && filename == METADATA && from.toString() == LATEST)
            val path = to.rawPath
            val prefix = "/$REPO/releases/download/"
            require(path.startsWith(prefix) && path.endsWith("/$METADATA") && to.rawQuery == null)
            val t = path.removePrefix(prefix).removeSuffix("/$METADATA")
            require(to.toString() == tagged(t, METADATA))
        } else {
            require(to.host == "release-assets.githubusercontent.com" &&
                to.rawPath.startsWith("/github-production-release-asset-") &&
                !to.rawPath.contains(".."))
        }
        return to
    }

    data class ApkIdentity(val applicationId: String, val versionCode: Long,
        val versionName: String?, val signerDigests: Set<String>, val debuggable: Boolean = false)

    fun metadataMatchesInstalled(r: Release, installed: ApkIdentity) =
        installed.applicationId == APP && installed.signerDigests == setOf(r.signerSha256)

    fun canInstall(r: Release, installed: ApkIdentity, archive: ApkIdentity): Boolean =
        metadataMatchesInstalled(r, installed) && r.versionCode > installed.versionCode &&
            archive.applicationId == APP && archive.versionCode == r.versionCode &&
            archive.versionName == r.versionName && !archive.debuggable && archive.signerDigests == installed.signerDigests

    data class InstallerCandidate(val packageName: String, val className: String,
        val system: Boolean, val exported: Boolean, val enabled: Boolean)

    // Allow only known platform/OEM installer package identities and an
    // actual enabled exported system component. Never delegate to a chooser,
    // arbitrary default MIME handler or even an unknown system viewer.
    private val installerPackages = setOf("com.android.packageinstaller",
        "com.google.android.packageinstaller", "com.samsung.android.packageinstaller",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller")
    fun trustedInstaller(candidates: List<InstallerCandidate>): InstallerCandidate? =
        candidates.filter { it.packageName in installerPackages && it.system && it.enabled &&
            it.exported && it.className.isNotBlank() }.distinctBy { it.packageName to it.className }.singleOrNull()

    private val managedFile = Regex("update--?[0-9]+\\.(part\\.apk|handoff\\.apk|apk)")
    fun isManagedFile(name: String) = managedFile.matches(name)
    fun isHandoff(name: String) = isManagedFile(name) && name.endsWith(".handoff.apk")

    data class Handoff(val version: Long, val sha256: String) {
        fun encoded(): String = "$version:$sha256"
    }
    fun handoff(value: String?): Handoff? {
        val parts = value?.split(':') ?: return null
        if (parts.size != 2 || !hash.matches(parts[1])) return null
        val code = parts[0].toLongOrNull() ?: return null
        if (code !in 1..Int.MAX_VALUE.toLong() || code.toString() != parts[0]) return null
        return Handoff(code, parts[1])
    }
    // A renamed handoff file stays protected even if the ledger write failed
    // or the process died before completing it. Only a verified newer/equal
    // installed version can make a valid recorded handoff obsolete.
    fun mayDiscard(name: String, record: Handoff?, installedCode: Long?): Boolean =
        isManagedFile(name) && (!isHandoff(name) || record != null && installedCode != null &&
            installedCode >= record.version)
    fun autoCheckDue(optIn: Boolean, foreground: Boolean, wifi: Boolean,
        nowMs: Long, lastAttemptMs: Long): Boolean =
        optIn && foreground && wifi && nowMs >= 0 && lastAttemptMs >= 0 &&
            (lastAttemptMs == 0L || nowMs >= lastAttemptMs && nowMs - lastAttemptMs >= 86_400_000L)

    enum class InstallerGate { REJECTED, SETTINGS_REQUIRED, USER_INSTALLER }
    fun installerGate(verified: Boolean, permission: Boolean): InstallerGate = when {
        !verified -> InstallerGate.REJECTED
        !permission -> InstallerGate.SETTINGS_REQUIRED
        else -> InstallerGate.USER_INSTALLER
    }

    fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // Shared bounded stream primitive; no partial acceptance. Callers check
    // cancellation/deadline/network on every chunk and atomically publish only
    // after the exact digest, size and package/signer gates.
    fun copyExact(input: InputStream, output: OutputStream, limit: Long,
        expectedSha: String?, check: () -> Unit, progress: (Long) -> Unit = {}): Long {
        require(limit > 0)
        var total = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check()
            val n = input.read(buffer)
            check()
            if (n == -1) break
            require(n > 0 && n.toLong() <= limit - total)
            output.write(buffer, 0, n)
            digest.update(buffer, 0, n)
            total += n
            progress(total)
        }
        if (expectedSha != null) require(total == limit && digest.digest().hex() == expectedSha)
        return total
    }
}
