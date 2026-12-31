package com.shelfpulse.ai.data.export

import android.graphics.Canvas
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import java.io.IOException
import kotlin.math.floor

/** A PDF must not silently discard notes. CSV/JSON remain available when the
 * bounded PDF layout cannot represent them. */
internal class PdfNotesCapacityException : IOException("Operator notes exceed safe PDF layout capacity")

internal object PdfOperatorNotes {
    const val LEFT = 30f
    const val WIDTH = 535
    const val BODY_BOTTOM = 795f
    const val CONTINUATION_TOP = 106f
    const val FIRST_TOP_GAP = 32f
    private const val MAX_NOTES_UTF16 = 16_384
    private const val MAX_PDF_PAGES = 32

    data class Slice(val pageNumber: Int, val firstLine: Int, val endLine: Int, val top: Float)
    data class Plan(val layout: StaticLayout, val slices: List<Slice>)

    fun plan(notes: String, paint: TextPaint, firstTop: Float): Plan? {
        if (notes.length > MAX_NOTES_UTF16 || !firstTop.isFinite() || firstTop < 0f || firstTop >= BODY_BOTTOM)
            throw PdfNotesCapacityException()
        if (notes.isBlank()) return null
        // Do not split or reverse strings ourselves, which would break shaping,
        // mixed bidi paragraphs, combining marks and UTF-16 surrogate pairs.
        val builder = StaticLayout.Builder.obtain(notes, 0, notes.length, paint, WIDTH)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setIncludePad(true)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(2f, 1f)
        // StaticLayout.Builder has used SIMPLE by default since API 23.
        // The current constant belongs to the API 29 LineBreaker class.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            builder.setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) builder.setUseLineSpacingFromFallbacks(true)
        val layout = builder.build()
        if (layout.lineCount <= 0 || layout.getLineStart(0) != 0 ||
            layout.getLineEnd(layout.lineCount - 1) != notes.length) throw PdfNotesCapacityException()
        for (line in 0 until layout.lineCount) {
            val left = layout.getLineLeft(line)
            val right = layout.getLineRight(line)
            if (!left.isFinite() || !right.isFinite() || left < -0.01f || right > WIDTH + 0.01f)
                throw PdfNotesCapacityException()
            val end = layout.getLineEnd(line)
            if (end > 0 && end < notes.length && Character.isHighSurrogate(notes[end - 1]) &&
                Character.isLowSurrogate(notes[end])) throw PdfNotesCapacityException()
        }
        val slices = mutableListOf<Slice>()
        var page = 1
        var start = 0
        while (start < layout.lineCount) {
            if (page > MAX_PDF_PAGES) throw PdfNotesCapacityException()
            val top = if (page == 1) firstTop else CONTINUATION_TOP
            val height = floor(BODY_BOTTOM - top).toInt()
            val lineTop = layout.getLineTop(start)
            var end = start
            while (end < layout.lineCount && layout.getLineBottom(end) - lineTop <= height) end++
            if (end == start) {
                if (page != 1) throw PdfNotesCapacityException()
            } else {
                slices.add(Slice(page, start, end, top))
                start = end
            }
            page++
        }
        return Plan(layout, slices)
    }

    fun draw(canvas: Canvas, plan: Plan, slice: Slice) {
        val layout = plan.layout
        val layoutTop = layout.getLineTop(slice.firstLine)
        val height = layout.getLineBottom(slice.endLine - 1) - layoutTop
        val saved = canvas.save()
        try {
            // The full shaped layout is reused; page windows only cut between
            // complete lines. Never draw beneath the reserved footer.
            canvas.clipRect(LEFT, slice.top, LEFT + WIDTH, slice.top + height)
            canvas.translate(LEFT, slice.top - layoutTop)
            layout.draw(canvas)
        } finally {
            canvas.restoreToCount(saved)
        }
    }
}
