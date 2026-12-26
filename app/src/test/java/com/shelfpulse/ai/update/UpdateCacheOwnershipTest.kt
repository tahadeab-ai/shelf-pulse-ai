package com.shelfpulse.ai.update

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCacheOwnershipTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun confirmedEvictionIsDistinctFromDanglingSymlinkOrUnexpectedDirectory() {
        val missing = File(temp.root, "update-123456.handoff.apk")
        assertTrue(UpdateCacheOwnership.isDefinitelyMissing(missing))
        val unexpected = temp.newFolder("update-123456.apk")
        assertFalse(UpdateCacheOwnership.isDefinitelyMissing(unexpected))
        val dangling = File(temp.root, "update-987654.handoff.apk")
        Files.createSymbolicLink(dangling.toPath(), missing.toPath())
        try { assertFalse(UpdateCacheOwnership.isDefinitelyMissing(dangling)) }
        finally { Files.delete(dangling.toPath()) }
    }

    @Test fun unresolvedExactInstallerDoesNotClaimProtectedPathOrChangeOlderHandoff() {
        val old = temp.newFile("update-123456.handoff.apk").apply { writeText("old") }
        val fresh = temp.newFile("update-234567.apk").apply { writeText("fresh") }
        repeat(4) {
            assertNull(UpdateCacheOwnership.resolveThenProtect<String>(fresh, temp.root) { target ->
                assertEquals("update-234567.handoff.apk", target.name)
                assertFalse(target.exists())
                null
            })
            assertEquals("fresh", fresh.readText())
            assertEquals("old", old.readText())
        }
    }

    @Test fun successfulExactResolutionPromotesAndProtectedRetryNeverOverwrites() {
        val file = temp.newFile("update-123456.apk").apply { writeText("payload") }
        val selected = UpdateCacheOwnership.resolveThenProtect(file, temp.root) { target ->
            assertTrue(file.exists())
            assertFalse(target.exists())
            "trusted"
        }!!
        assertFalse(file.exists())
        assertEquals("payload", selected.first.readText())
        assertNull(UpdateCacheOwnership.resolveThenProtect<String>(selected.first, temp.root) { null })
        assertEquals(selected, UpdateCacheOwnership.resolveThenProtect(selected.first, temp.root) { "trusted" })
        assertEquals("payload", selected.first.readText())
        val collision = temp.newFile(file.name).apply { writeText("other") }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateCacheOwnership.resolveThenProtect(collision, temp.root) { "trusted" }
        }
        assertEquals("other", collision.readText())
        assertEquals("payload", selected.first.readText())
    }
}
