package com.shelfpulse.ai.data.export

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.text.TextPaint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor

/** Actual Android PdfDocument -> FileProvider -> PdfRenderer, synthetic inputs only.
 * No inventory DB writes, no detector, no provider/network calls. */
@RunWith(AndroidJUnit4::class)
class PdfOperatorNotesRenderTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun paint() = TextPaint().apply {
        color = 0xFF0F172A.toInt()
        textSize = 12f
        isAntiAlias = true
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun renderedHasInk(bitmap: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        for (y in y0.coerceAtLeast(0) until y1.coerceAtMost(bitmap.height)) {
            for (x in x0.coerceAtLeast(0) until x1.coerceAtMost(bitmap.width)) {
                val c = bitmap.getPixel(x, y)
                if (Color.red(c) < 210 && Color.green(c) < 210 && Color.blue(c) < 210) return true
            }
        }
        return false
    }

    private fun renderAndCheck(notes: String, withPhoto: Boolean, expectedMultiPage: Boolean) {
        val id = System.nanoTime()
        val file = File(context.cacheDir, "exports/shelfpulse_session_${id}_report.pdf")
        val photo = if (withPhoto) Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.LTGRAY) } else null
        val firstTop = if (withPhoto) 565f else 287f
        val plan = requireNotNull(PdfOperatorNotes.plan(notes, paint(), firstTop))
        val layout = plan.layout
        var nextLine = 0
        for (slice in plan.slices) {
            assertEquals(nextLine, slice.firstLine)
            assertTrue(slice.endLine > slice.firstLine)
            nextLine = slice.endLine
            val height = layout.getLineBottom(slice.endLine - 1) - layout.getLineTop(slice.firstLine)
            assertTrue(slice.top + height <= PdfOperatorNotes.BODY_BOTTOM)
            for (line in slice.firstLine until slice.endLine) {
                val boundary = layout.getLineEnd(line)
                assertFalse(boundary > 0 && boundary < notes.length &&
                    Character.isHighSurrogate(notes[boundary - 1]) && Character.isLowSurrogate(notes[boundary]))
                assertTrue(layout.getLineRight(line) <= PdfOperatorNotes.WIDTH + 0.01f)
            }
        }
        assertEquals(layout.lineCount, nextLine)
        assertEquals(notes.length, layout.getLineEnd(nextLine - 1))
        val expectedPages = plan.slices.last().pageNumber
        assertEquals(expectedMultiPage, expectedPages > 1)
        try {
            assertFalse(file.exists())
            val uri = ExportManager.exportPdfReport(context, InventorySession(
                id = id, shelfLocation = "Synthetic shelf", totalCount = 0,
                operatorNotes = notes, mode = MANUAL_SNAP_MODE
            ), emptyList(), photo)
            assertTrue(file.length() > 0)
            val descriptor = requireNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
            PdfRenderer(descriptor).use { renderer ->
                assertEquals(expectedPages, renderer.pageCount)
                for (index in 0 until renderer.pageCount) {
                    renderer.openPage(index).use { page ->
                        assertEquals(595, page.width)
                        assertEquals(842, page.height)
                        val pixels = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            pixels.eraseColor(Color.WHITE)
                            page.render(pixels, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            assertTrue("header missing", renderedHasInk(pixels, 20, 10, 575, 70))
                            assertTrue("footer missing", renderedHasInk(pixels, 30, 812, 565, 829))
                            val slice = plan.slices.firstOrNull { it.pageNumber == index + 1 }
                            if (slice != null) {
                                val offset = layout.getLineTop(slice.firstLine)
                                for (line in slice.firstLine until slice.endLine) {
                                    val text = notes.substring(layout.getLineStart(line), layout.getLineEnd(line))
                                    if (text.isBlank()) continue
                                    val top = floor(slice.top + layout.getLineTop(line) - offset).toInt()
                                    val bottom = ceil(slice.top + layout.getLineBottom(line) - offset).toInt()
                                    assertTrue("Missing ink: page ${index + 1}, line $line",
                                        renderedHasInk(pixels, 29, top, 566, bottom))
                                }
                                val endY = ceil(slice.top + layout.getLineBottom(slice.endLine - 1) - offset).toInt()
                                assertFalse("left overflow", renderedHasInk(pixels, 0, slice.top.toInt(), 28, endY))
                                assertFalse("right overflow", renderedHasInk(pixels, 567, slice.top.toInt(), 595, endY))
                                assertFalse("notes overlap reserved footer",
                                    renderedHasInk(pixels, 30, 796, 565, 808))
                            }
                        } finally {
                            pixels.recycle()
                        }
                    }
                }
            }
            if (photo != null) assertFalse("caller-owned photo recycled", photo.isRecycled)
        } finally {
            photo?.recycle()
            file.delete()
        }
    }

    @Test fun shortMixedBidiNoteAndBlankLineRenderOnFirstPage() {
        renderAndCheck("First line: رف A 12 😀\n\nالسطر الأخير SKU-001", false, false)
    }

    @Test fun longUnbreakableMixedNotesWithPhotoContinueWithoutMissingRenderedLines() {
        val notes = buildString {
            append("BEGIN NOTE | بداية\n")
            append("SKU001".repeat(90))
            append(" 😀 نهاية الرمز\n\n")
            for (i in 1..100) append("Line $i • رف $i • SKU-ABC-123 😀\n")
            append("LAST LINE END | نهاية الملاحظات")
        }
        renderAndCheck(notes, true, true)
    }

    @Test fun excessiveTextOrPageCountFailsBeforeCreatingPdf() {
        for (notes in listOf("x".repeat(16_385), "X\n".repeat(2_000))) {
            val id = System.nanoTime()
            val file = File(context.cacheDir, "exports/shelfpulse_session_${id}_report.pdf")
            assertFalse(file.exists())
            try {
                try {
                    ExportManager.exportPdfReport(context, InventorySession(
                        id = id, shelfLocation = "Synthetic shelf", totalCount = 0,
                        operatorNotes = notes, mode = MANUAL_SNAP_MODE
                    ), emptyList())
                    fail("Expected explicit capacity failure")
                } catch (_: PdfNotesCapacityException) {
                    assertFalse("A partial PDF was published", file.exists())
                }
            } finally {
                file.delete()
            }
        }
    }
}
