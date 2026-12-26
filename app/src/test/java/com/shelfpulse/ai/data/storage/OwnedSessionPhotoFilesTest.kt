package com.shelfpulse.ai.data.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class OwnedSessionPhotoFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun keepsReferencedAndUnknownFilesAndReclaimsNormalOrphans() = runBlocking {
        val root = temp.newFolder()
        val normal = File(root, "session_photos").apply { mkdir() }
        val orphan = File(normal, "session_1.jpg").apply { writeText("orphan") }
        val shared = File(normal, "session_2.jpg").apply { writeText("linked") }
        val pending = File(normal, "session_5.jpg").apply { writeText("only candidate bytes") }
        val unknown = File(normal, "session_03.jpg").apply { writeText("unknown") }
        val overflow = File(normal, "session_9223372036854775808.jpg").apply { writeText("unknown") }
        val foreign = File(root, "foreign.jpg").apply { writeText("foreign") }
        val link = Files.createSymbolicLink(File(normal, "session_4.jpg").toPath(), foreign.toPath())
        val checked = mutableListOf<String>()
        OwnedSessionPhotoFiles.reconcileNormal(root, { it == 5L }) { checked += it; it == shared.absolutePath }
        assertFalse(orphan.exists())
        assertEquals("linked", shared.readText())
        assertEquals("only candidate bytes", pending.readText())
        assertEquals("unknown", unknown.readText())
        assertEquals("unknown", overflow.readText())
        assertEquals("foreign", foreign.readText())
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(setOf(orphan.absolutePath, shared.absolutePath), checked.toSet())
    }

    @Test fun reapsOnlyExactUnreferencedManualStagingFiles() = runBlocking {
        val root = temp.newFolder()
        val normal = File(root, "session_photos").apply { mkdir() }
        val stage = File(normal, "manual-stage-12345678-1234-1234-1234-123456789abc.jpg").apply { writeText("stage") }
        val linked = File(normal, "manual-stage-12345678-1234-1234-1234-123456789abd.jpg").apply { writeText("linked") }
        val foreign = File(normal, "manual-stage-unknown.jpg").apply { writeText("foreign") }
        val link = Files.createSymbolicLink(File(normal, "manual-stage-12345678-1234-1234-1234-123456789abe.jpg").toPath(), foreign.toPath())
        OwnedSessionPhotoFiles.reconcileNormal(root, { false }) { it == linked.absolutePath }
        assertFalse(stage.exists())
        assertTrue(linked.exists())
        assertEquals("foreign", foreign.readText())
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test fun onlyExactOwnedSessionCanBeDeletedAndReferenceLookupFailsClosed() = runBlocking {
        val root = temp.newFolder()
        val restored = File(root, "portable_restore_photos/restore-12345678-1234-1234-1234-123456789abc").apply { mkdirs() }
        val owned = File(restored, "session_9.jpg").apply { writeText("restored") }
        val outside = temp.newFile("session_9.jpg").apply { writeText("outside") }
        OwnedSessionPhotoFiles.removeIfUnreferenced(root, outside.absolutePath, 9L) { fail("outside checked"); false }
        OwnedSessionPhotoFiles.removeIfUnreferenced(root, owned.absolutePath, 8L) { fail("wrong owner checked"); false }
        try {
            OwnedSessionPhotoFiles.removeIfUnreferenced(root, owned.absolutePath, 9L) { throw IOException("DB unavailable") }
            fail("Expected reference check failure")
        } catch (_: IOException) { }
        assertEquals("restored", owned.readText())
        OwnedSessionPhotoFiles.removeIfUnreferenced(root, owned.absolutePath, 9L) { true }
        assertTrue(owned.exists())
        OwnedSessionPhotoFiles.removeIfUnreferenced(root, owned.absolutePath, 9L) { false }
        assertFalse(owned.exists())
        assertEquals("outside", outside.readText())
    }
}
