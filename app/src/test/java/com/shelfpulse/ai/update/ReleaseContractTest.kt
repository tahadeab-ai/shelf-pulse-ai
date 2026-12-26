package com.shelfpulse.ai.update

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import org.json.JSONObject

class ReleaseContractTest {
    private val signer = "a".repeat(64)
    private val bytes = byteArrayOf(1, 2, 3)
    private fun json() = JSONObject().put("schemaVersion", 1)
        .put("applicationId", ReleaseContract.APP).put("tag", "v2.4.1")
        .put("apkFilename", ReleaseContract.APK).put("versionCode", 14)
        .put("versionName", "2.4.1").put("apkUrl", ReleaseContract.tagged("v2.4.1", ReleaseContract.APK))
        .put("sha256", ReleaseContract.sha(bytes)).put("sizeBytes", 3)
        .put("signerSha256", signer).put("changelog", "إصلاحات\nFixes")
    private fun parse(j: JSONObject = json()) = ReleaseContract.parse(j.toString().toByteArray())
    private fun rejected(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: Exception) {}
    }

    @Test fun strictFeed() {
        val r = parse()
        assertEquals(14L, r.versionCode)
        assertEquals("إصلاحات\nFixes", r.changelog)
        assertEquals("x".repeat(2000), parse(json().put("changelog", "x".repeat(2000))).changelog)
        val escaped = "Quote: \" slash: \\ emoji: 🧪 Arabic: عربي"
        assertEquals(escaped, parse(json().put("changelog", escaped)).changelog)
        rejected { parse(json().put("changelog", "x".repeat(15000))) }
        rejected { ReleaseContract.parse(("{\"schema\\u0056ersion\":1," + json().toString().substring(1)).toByteArray()) }
        rejected { ReleaseContract.parse(json().put("changelog", "SENTINEL").toString().replace("SENTINEL", "\\uD800").toByteArray()) }
        rejected { ReleaseContract.parse(json().put("changelog", "SENTINEL").toString().replace("SENTINEL", "\\q").toByteArray()) }
        rejected { parse(json().put("schemaVersion", 2)) }
        rejected { parse(json().put("applicationId", "other.app")) }
        rejected { parse(json().put("versionCode", "14")) }
        rejected { parse(json().put("versionCode", 0)) }
        rejected { parse(json().put("versionName", "2.4.1-rc1")) }
        rejected { parse(json().put("tag", "v2.4.0")) }
        rejected { parse(json().put("sizeBytes", ReleaseContract.MAX_APK + 1)) }
        rejected { parse(json().put("sha256", "x".repeat(64))) }
        rejected { parse(json().put("signerSha256", "a".repeat(63))) }
        rejected { parse(json().put("changelog", "x".repeat(2001))) }
        rejected { parse(json().put("unknown", 1)) }
        rejected { parse(json().apply { remove("signerSha256") }) }
        rejected { parse(json().put("apkUrl", "https://evil.example/file.apk")) }
        rejected { parse(json().put("apkUrl", "https://github.com/other/repo/releases/download/v2.4.1/" + ReleaseContract.APK)) }
        rejected { ReleaseContract.parse(("{\"schemaVersion\":1," + json().toString().substring(1)).toByteArray()) }
        rejected { ReleaseContract.parse((json().toString() + "{}").toByteArray()) }
        rejected { ReleaseContract.parse(ByteArray(ReleaseContract.MAX_METADATA + 1)) }
        rejected { ReleaseContract.parse(byteArrayOf(0xc3.toByte(), 0x28)) }
    }
    @Test fun redirectsAreSameRepoOrDedicatedReleaseCdn() {
        val latest = URI(ReleaseContract.LATEST)
        val tagged = URI(ReleaseContract.tagged("v2.4.1", ReleaseContract.METADATA))
        val cdn = URI("https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/123/file?sig=abc")
        assertEquals(tagged, ReleaseContract.redirect(latest, tagged.toString(), ReleaseContract.METADATA, null))
        assertEquals(cdn, ReleaseContract.redirect(tagged, cdn.toString(), ReleaseContract.METADATA, null))
        val apk = URI(ReleaseContract.tagged("v2.4.1", ReleaseContract.APK))
        assertEquals(cdn, ReleaseContract.redirect(apk, cdn.toString(), ReleaseContract.APK, "v2.4.1"))
        for (bad in listOf("http://release-assets.githubusercontent.com/github-production-release-asset-2e65be/123/file",
            "https://release-assets.githubusercontent.com.evil.example/github-production-release-asset-2e65be/123/file",
            "https://user@release-assets.githubusercontent.com/github-production-release-asset-2e65be/123/file",
            "https://release-assets.githubusercontent.com:444/github-production-release-asset-2e65be/123/file",
            "https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/123/file#bad",
            "https://github.com/other/repo/releases/download/v2.4.1/release.json",
            "https://github.com/" + ReleaseContract.REPO + "/releases/download/v2.4.1-beta/release.json")) {
            rejected { ReleaseContract.redirect(latest, bad, ReleaseContract.METADATA, null) }
        }
        rejected { ReleaseContract.redirect(cdn, "https://github.com", ReleaseContract.APK, "v2.4.1") }
        rejected { ReleaseContract.redirect(apk, ReleaseContract.tagged("v2.4.2", ReleaseContract.APK), ReleaseContract.APK, "v2.4.1") }
    }
    @Test fun packageIdentityAndSignerContinuity() {
        val r = parse()
        val installed = ReleaseContract.ApkIdentity(ReleaseContract.APP, 13L, "2.4.0", setOf(signer))
        val good = installed.copy(versionCode = 14, versionName = "2.4.1")
        assertTrue(ReleaseContract.canInstall(r, installed, good))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(debuggable = true)))
        assertFalse(ReleaseContract.canInstall(r, installed.copy(versionCode = 14), good))
        assertFalse(ReleaseContract.canInstall(r, installed.copy(versionCode = 15), good))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(applicationId = "not.ours")))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(versionName = "2.4.2")))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(versionCode = 15)))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(signerDigests = emptySet())))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(signerDigests = setOf("b".repeat(64)))))
        assertFalse(ReleaseContract.canInstall(r, installed, good.copy(signerDigests = setOf(signer, "b".repeat(64)))))
        assertFalse(ReleaseContract.metadataMatchesInstalled(r, installed.copy(signerDigests = setOf("b".repeat(64)))))
    }
    @Test fun installerResolutionRejectsArbitraryAndAmbiguousHandlers() {
        val trusted = ReleaseContract.InstallerCandidate("com.android.packageinstaller", "Installer", true, true, true)
        val viewer = ReleaseContract.InstallerCandidate("other.viewer", "Viewer", false, true, true)
        val impersonator = trusted.copy(system = false)
        val ambiguous = trusted.copy(packageName = "com.google.android.packageinstaller")
        assertEquals(trusted, ReleaseContract.trustedInstaller(listOf(viewer, trusted)))
        assertEquals(trusted, ReleaseContract.trustedInstaller(listOf(trusted, trusted)))
        assertNull(ReleaseContract.trustedInstaller(listOf(viewer, impersonator)))
        assertNull(ReleaseContract.trustedInstaller(listOf(trusted.copy(exported = false))))
        assertNull(ReleaseContract.trustedInstaller(listOf(trusted.copy(enabled = false))))
        assertNull(ReleaseContract.trustedInstaller(listOf(trusted, ambiguous)))
        assertNull(ReleaseContract.trustedInstaller(listOf(viewer.copy(system = true))))
        assertNull(ReleaseContract.trustedInstaller(listOf(trusted.copy(packageName = "com.samsung.android.packageinstaller"))))
    }

    @Test fun protectedHandoffCannotBeDiscardedUntilRecordedVersionIsObsolete() {
        val name = "update-123.handoff.apk"
        val record = ReleaseContract.Handoff(14, signer)
        assertEquals(record, ReleaseContract.handoff(record.encoded()))
        assertNull(ReleaseContract.handoff("14:wrong"))
        assertNull(ReleaseContract.handoff("014:" + signer))
        assertTrue(ReleaseContract.isHandoff(name))
        assertFalse(ReleaseContract.mayDiscard(name, record, 13))
        assertFalse(ReleaseContract.mayDiscard(name, record, null))
        assertFalse(ReleaseContract.mayDiscard(name, null, 99))
        assertTrue(ReleaseContract.mayDiscard(name, record, 14))
        assertTrue(ReleaseContract.mayDiscard("update-123.part.apk", null, null))
        assertTrue(ReleaseContract.mayDiscard("update-123.apk", null, null))
        assertFalse(ReleaseContract.mayDiscard("../update-123.apk", null, 99))
    }

    @Test fun discoveryRequiresOptInForegroundWifiAndDailyThrottle() {
        val last = 1_000_000L
        val day = 86_400_000L
        assertFalse(ReleaseContract.autoCheckDue(false, true, true, last + day, last))
        assertFalse(ReleaseContract.autoCheckDue(true, false, true, last + day, last))
        assertFalse(ReleaseContract.autoCheckDue(true, true, false, last + day, last))
        assertFalse(ReleaseContract.autoCheckDue(true, true, true, last + day - 1, last))
        assertFalse(ReleaseContract.autoCheckDue(true, true, true, last - 1, last))
        assertTrue(ReleaseContract.autoCheckDue(true, true, true, last + day, last))
        assertTrue(ReleaseContract.autoCheckDue(true, true, true, last, 0))
    }

    @Test fun installerRequiresVerificationAndUserPermission() {
        assertEquals(ReleaseContract.InstallerGate.REJECTED, ReleaseContract.installerGate(false, false))
        assertEquals(ReleaseContract.InstallerGate.REJECTED, ReleaseContract.installerGate(false, true))
        assertEquals(ReleaseContract.InstallerGate.SETTINGS_REQUIRED, ReleaseContract.installerGate(true, false))
        assertEquals(ReleaseContract.InstallerGate.USER_INSTALLER, ReleaseContract.installerGate(true, true))
    }
    @Test fun copyRejectsCorruptShortAndOversizeAndCancellation() {
        val digest = ReleaseContract.sha(bytes)
        val out = ByteArrayOutputStream()
        assertEquals(3L, ReleaseContract.copyExact(ByteArrayInputStream(bytes), out, 3, digest, {}))
        assertArrayEquals(bytes, out.toByteArray())
        rejected { ReleaseContract.copyExact(ByteArrayInputStream(byteArrayOf(1,2,4)), ByteArrayOutputStream(), 3, digest, {}) }
        rejected { ReleaseContract.copyExact(ByteArrayInputStream(byteArrayOf(1,2)), ByteArrayOutputStream(), 3, digest, {}) }
        rejected { ReleaseContract.copyExact(ByteArrayInputStream(byteArrayOf(1,2,3,4)), ByteArrayOutputStream(), 3, digest, {}) }
        rejected { ReleaseContract.copyExact(ByteArrayInputStream(bytes), ByteArrayOutputStream(), 3, digest,
            { throw java.util.concurrent.CancellationException() }) }
    }
}
