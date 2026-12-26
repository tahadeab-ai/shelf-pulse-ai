package com.shelfpulse.ai.update

import org.junit.Assert.*
import org.junit.Test

class RetainedUpdateRecoveryTest {
    private val signer = "a".repeat(64)
    private val digest = "b".repeat(64)
    private val installed = ReleaseContract.ApkIdentity(ReleaseContract.APP, 14L, "2.5.0", setOf(signer))
    private val old = ReleaseContract.Handoff(15L, digest)
    private val archive = ReleaseContract.ApkIdentity(ReleaseContract.APP, 15L, "2.5.1", setOf(signer))
    private val name = "update-123.handoff.apk"

    @Test fun retainedAIsSelectableWithoutNewerFeedBOrAnyNetworkDescriptor() {
        val entry = name to old
        // B is only current remote metadata; retained A is still local after
        // deselection/restart, with no persisted feed descriptor required.
        assertEquals(entry, ReleaseContract.latestRetained(listOf(entry), installed.versionCode))
        val local = ReleaseContract.localRetainedRelease(old, installed, archive, 100L)!!
        assertEquals(old.version, local.versionCode)
        assertEquals(old.sha256, local.sha256)
        assertEquals(100L, local.sizeBytes)
        assertEquals("", local.apkUrl)
        assertEquals("", local.tag)
        assertEquals("", local.changelog)
        assertTrue(ReleaseContract.canInstall(local, installed, archive))
    }

    @Test fun highestKnownUnambiguousOnlyAndNeverDowngradeOrGuess() {
        val a = name to old
        val b = "update-456.handoff.apk" to old.copy(version = 16L)
        assertEquals(b, ReleaseContract.latestRetained(listOf(a, b), 14L))
        assertNull(ReleaseContract.latestRetained(listOf(a, b), 16L))
        assertNull(ReleaseContract.latestRetained(listOf(a, b, "update-789.handoff.apk" to b.second), 14L))
        assertNull(ReleaseContract.latestRetained(listOf("update-123.apk" to old), 14L))
        assertNull(ReleaseContract.latestRetained(listOf(name to old.copy(sha256 = "invalid")), 14L))
        assertNull(ReleaseContract.latestRetained(List(ReleaseContract.MAX_RETAINED_SCAN + 1) {
            "update-${it + 100}.handoff.apk" to old.copy(version = 15L + it)
        }, 14L))
    }

    @Test fun localDescriptorRejectsWrongIdentitySignerCodeDebugNameOrSize() {
        fun resolve(id: ReleaseContract.ApkIdentity, size: Long = 100L, current: ReleaseContract.ApkIdentity = installed) =
            ReleaseContract.localRetainedRelease(old, current, id, size)
        assertNull(resolve(archive.copy(applicationId = "other")))
        assertNull(resolve(archive.copy(versionCode = 16L)))
        assertNull(resolve(archive.copy(versionName = "2.5.1-test")))
        assertNull(resolve(archive.copy(signerDigests = setOf("c".repeat(64)))))
        assertNull(resolve(archive.copy(debuggable = true)))
        assertNull(resolve(archive, current = installed.copy(versionCode = 15L)))
        assertNull(resolve(archive, current = installed.copy(debuggable = true)))
        assertNull(resolve(archive, current = installed.copy(signerDigests = emptySet())))
        assertNull(resolve(archive, 0L))
        assertNull(resolve(archive, ReleaseContract.MAX_APK + 1L))
    }
}
