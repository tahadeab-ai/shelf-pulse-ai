package com.shelfpulse.ai.update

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
    // comments, trailing tokens or non-JSON whitespace, malformed UTF-8 or escapes.
    fun parse(bytes: ByteArray): Release {
        require(bytes.size in 1..MAX_METADATA)
        val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        var pos = 0
        fun ws() { while (pos < raw.length && raw[pos] in " \t\r\n") pos++ }
        fun take(c: Char): Boolean { ws(); if (pos < raw.length && raw[pos] == c) { pos++; return true }; return false }
        // Scan and decode strings iteratively. A regex with repeated
        // alternatives on even a bounded untrusted string can recurse on the
        // JVM stack (e.g. a 2 KiB changelog); never raise the stack or relax
        // escaping/control/Unicode checks.
        fun string(): String {
            require(take('"'))
            val result = StringBuilder()
            while (pos < raw.length) {
                val c = raw[pos++]
                when {
                    c == '"' -> return result.toString().also {
                        require(Charsets.UTF_8.newEncoder().canEncode(it))
                    }
                    c == '\\' -> {
                        require(pos < raw.length)
                        when (val escaped = raw[pos++]) {
                            '"', '\\', '/' -> result.append(escaped)
                            'b' -> result.append('\b')
                            'f' -> result.append('\u000c')
                            'n' -> result.append('\n')
                            'r' -> result.append('\r')
                            't' -> result.append('\t')
                            'u' -> {
                                var code = 0
                                repeat(4) {
                                    require(pos < raw.length)
                                    val h = raw[pos++]
                                    require(h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F')
                                    code = code * 16 + requireNotNull(h.digitToIntOrNull(16))
                                }
                                result.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("Invalid JSON escape")
                        }
                    }
                    c < ' ' -> throw IllegalArgumentException("Invalid JSON control")
                    else -> result.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }
        fun number(): Long {
            ws()
            require(pos < raw.length && raw[pos] in '1'..'9')
            val start = pos++
            while (pos < raw.length && raw[pos] in '0'..'9') {
                require(pos - start < 18)
                pos++
            }
            return raw.substring(start, pos).toLong()
        }
        val values = mutableMapOf<String, Any>()
        require(take('{'))
        do {
            val k = string()
            require(k in fields && k !in values && take(':'))
            values[k] = if (k in setOf("schemaVersion", "versionCode", "sizeBytes"))
                number() else string()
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
    private val installerPackages = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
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
    const val MAX_RETAINED_SCAN = 32
    /** A single newest known path, never guess between copies with the same code.
     * The selected record and file still require full independent verification. */
    fun latestRetained(entries: List<Pair<String, Handoff>>, installedCode: Long): Pair<String, Handoff>? {
        if (entries.size > MAX_RETAINED_SCAN || installedCode < 0 ||
            entries.any { !isHandoff(it.first) || handoff(it.second.encoded()) != it.second } ||
            entries.map { it.first }.distinct().size != entries.size) return null
        val eligible = entries.filter { it.second.version > installedCode }
        val highest = eligible.maxOfOrNull { it.second.version } ?: return null
        return eligible.singleOrNull { it.second.version == highest }
    }

    /** A local-only descriptor derived from authenticated ledger bytes and the
     * exact installed/archive identity. Deliberately no tag, URL or changelog:
     * this is not a fresh feed, and the caller must stream-check the ledger
     * digest before selecting it for the separate user verification action. */
    fun localRetainedRelease(marker: Handoff, installed: ApkIdentity, archive: ApkIdentity,
        size: Long): Release? {
        if (handoff(marker.encoded()) != marker || size !in 1..MAX_APK || installed.debuggable) return null
        val name = archive.versionName ?: return null
        if (!version.matches(name)) return null
        val signer = installed.signerDigests.singleOrNull() ?: return null
        if (!hash.matches(signer)) return null
        val local = Release(marker.version, name, "", "", marker.sha256, size, signer, "")
        return local.takeIf { canInstall(it, installed, archive) }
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
