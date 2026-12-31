package com.shelfpulse.ai.data.export

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Path

class PdfReportPublicationTest {
    @get:Rule val folder = TemporaryFolder()
    private val prior = "previous complete PDF".toByteArray()
    private val next = "new complete PDF".toByteArray()

    @Test fun writeSyncAndMoveFailuresPreservePriorAndRemoveOnlyOwnedTemp() {
        for (phase in listOf("write", "sync", "move")) {
            val directory = folder.newFolder(phase)
            val target = directory.resolve("report.pdf").apply { writeBytes(prior) }
            val unrelated = directory.resolve(".shelfpulse-pdf-unrelated.tmp").apply { writeText("keep") }
            var syncCalled = false
            var moveCalled = false
            try {
                PdfReportPublication.publish(target, write = { output ->
                    output.write(next)
                    if (phase == "write") throw IOException("injected write failure")
                }, sync = { output ->
                    syncCalled = true
                    if (phase == "sync") throw IOException("injected sync failure")
                    output.fd.sync()
                }, atomicMove = { _: Path, _: Path ->
                    moveCalled = true
                    throw AtomicMoveNotSupportedException("synthetic", "synthetic", "injected move failure")
                })
                fail("Expected $phase failure")
            } catch (_: IOException) {
                assertArrayEquals(prior, target.readBytes())
                assertEquals("keep", unrelated.readText())
                assertEquals(setOf(target.name, unrelated.name), directory.list()!!.toSet())
                assertEquals(phase != "write", syncCalled)
                assertEquals(phase == "move", moveCalled)
            }
        }
    }

    @Test fun successfulPublicationReplacesOnlyCompleteReport() {
        val directory = folder.newFolder()
        val target = directory.resolve("report.pdf").apply { writeBytes(prior) }
        val unrelated = directory.resolve(".shelfpulse-pdf-unrelated.tmp").apply { writeText("keep") }
        PdfReportPublication.publish(target) { it.write(next) }
        assertArrayEquals(next, target.readBytes())
        assertEquals("keep", unrelated.readText())
        assertEquals(setOf(target.name, unrelated.name), directory.list()!!.toSet())
    }

    @Test fun failedFirstPublicationDoesNotCreateDestination() {
        val directory = folder.newFolder()
        val target = directory.resolve("report.pdf")
        try {
            PdfReportPublication.publish(target) { output ->
                output.write(next)
                throw IOException("injected write failure")
            }
            fail("Expected write failure")
        } catch (_: IOException) {
            assertFalse(target.exists())
            assertTrue(directory.list()!!.isEmpty())
        }
    }
}
