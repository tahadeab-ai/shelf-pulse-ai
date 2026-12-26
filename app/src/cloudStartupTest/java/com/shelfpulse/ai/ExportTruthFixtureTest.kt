package com.shelfpulse.ai

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.export.MissingProofPhotoException
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import java.io.File
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExportTruthFixtureTest {
    @Test fun actualJpegOrExplicitMissingAndPdfEvidence() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.MODEL_FREE && app.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val en = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.ENGLISH) })
        val ar = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("ar")) })
        check(en.getString(R.string.export_missing_proof_photo).contains("No readable photo"))
        check(ar.getString(R.string.export_missing_proof_photo).contains("لا توجد صورة"))
        check(en.getString(R.string.export_pdf_photo_absent) != ar.getString(R.string.export_pdf_photo_absent))

        val session = InventorySession(id = 7041, shelfLocation = "Synthetic shelf", totalCount = 1, mode = MANUAL_SNAP_MODE)
        val record = ShelfScanRecord(sessionId = session.id, x1 = .1f, y1 = .2f, x2 = .4f, y2 = .7f, confidence = 0f, classId = 0, isManual = true)
        val exports = File(en.cacheDir, "exports")
        val original = exports.listFiles()?.map { it.name }?.toSet().orEmpty()
        fun requireMissing(s: InventorySession) {
            val result = runCatching { ExportManager.exportAnnotatedImage(en, null, s, listOf(record)) }
            check(result.exceptionOrNull() is MissingProofPhotoException)
            check(exports.listFiles()?.map { it.name }?.toSet().orEmpty() == original)
        }
        requireMissing(session)
        val corrupt = File.createTempFile("synthetic-invalid-", ".jpg", en.cacheDir).apply { writeText("not a JPEG") }
        try { requireMissing(session.copy(photoPath = corrupt.absolutePath)) } finally { corrupt.delete() }

        // PdfRenderer's image metadata accessor does not reliably enumerate
        // bitmap XObjects emitted by PdfDocument. Verify the actual visible
        // raster in an interior area of the known synthetic photo. The
        // 595 x 842 report layout places the image at x≈111..484, y=235..515.
        // This patch avoids the overlay brackets and bottom watermark.
        fun photoPixels(page: PdfRenderer.Page): Int {
            check(page.width == 595 && page.height == 842)
            val rendered = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
            try {
                page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val pixels = IntArray(100 * 100)
                rendered.getPixels(pixels, 0, 100, 250, 320, 100, 100)
                return pixels.count {
                    kotlin.math.abs(Color.red(it) - 25) <= 15 &&
                        kotlin.math.abs(Color.green(it) - 77) <= 15 &&
                        kotlin.math.abs(Color.blue(it) - 124) <= 15
                }
            } finally { rendered.recycle() }
        }

        // The report remains available with an explicit statement, not fabricated photo evidence.
        val absentPdf = ExportManager.exportPdfReport(en, session, listOf(record))
        check(en.contentResolver.getType(absentPdf) == "application/pdf")
        val absentFd = requireNotNull(en.contentResolver.openFileDescriptor(absentPdf, "r"))
        PdfRenderer(absentFd).use { pdf ->
            check(pdf.pageCount == 1)
            pdf.openPage(0).use { page ->
                val content = page.textContents.joinToString(" ") { it.text }
                check(content.contains("PHOTO EVIDENCE NOT AVAILABLE"))
                val matching = photoPixels(page)
                Log.i("ShelfPulseExportQA", "SHELFPULSE_ABSENT_PDF_SYNTHETIC_PIXELS $matching/10000")
                check(matching < 100)
            }
        }
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(25, 77, 124)) }
        try {
            val jpeg = ExportManager.exportAnnotatedImage(en, bitmap, session, listOf(record))
            check(en.contentResolver.getType(jpeg) == "image/jpeg")
            val bytes = requireNotNull(en.contentResolver.openInputStream(jpeg)).use { it.readBytes() }
            check(bytes.size > 16 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            try { check(decoded.width == 320 && decoded.height == 240) } finally { decoded.recycle() }
            check(!bitmap.isRecycled)
            val withPhoto = ExportManager.exportPdfReport(en, session.copy(id = 7042), listOf(record), bitmap)
            val imageFd = requireNotNull(en.contentResolver.openFileDescriptor(withPhoto, "r"))
            PdfRenderer(imageFd).use { pdf ->
                check(pdf.pageCount == 1)
                pdf.openPage(0).use { page ->
                    val matching = photoPixels(page)
                    Log.i("ShelfPulseExportQA", "SHELFPULSE_PRESENT_PDF_SYNTHETIC_PIXELS $matching/10000")
                    check(matching >= 9500)
                    check(!page.textContents.joinToString(" ") { it.text }.contains("PHOTO EVIDENCE NOT AVAILABLE"))
                }
            }
        } finally { bitmap.recycle() }
        check(exports.listFiles()?.none { it.extension == "csv" } != false)
        Log.i("ShelfPulseExportQA", "SHELFPULSE_EXPORT_TRUTH_ACTUAL_JPEG_PDF_MISSING_PASS")
    }
}
