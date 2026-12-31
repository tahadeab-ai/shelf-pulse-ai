package com.shelfpulse.ai.data.csv

import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import com.shelfpulse.ai.domain.model.ReportTimeZone
import java.util.TimeZone
import java.util.Date
import java.util.Locale

object CsvExporter {

    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    fun exportSessionToCsvString(
        session: InventorySession,
        records: List<ShelfScanRecord>,
        zone: TimeZone = TimeZone.getDefault()
    ): String {
        val dateFormat = ReportTimeZone.formatter("yyyy-MM-dd HH:mm:ss Z", Locale.US, zone)
        val dateString = dateFormat.format(Date(session.timestamp))

        val sb = StringBuilder()
        // Prepend UTF-8 BOM
        sb.append("\uFEFF")

        // Metadata Header
        sb.append("Session ID,Timestamp,Shelf Location,Front Facings,Depth Multiplier,Total Count,Mode,Operator Notes\n")
        sb.append(CsvCell.delimiterCell(session.id.toString())).append(",")
        sb.append(CsvCell.delimiterCell(dateString)).append(",")
        sb.append(CsvCell.literalText(session.shelfLocation)).append(",")
        sb.append(session.frontFacings).append(",")
        sb.append(session.depthMultiplier).append(",")
        sb.append(session.totalCount).append(",")
        sb.append(CsvCell.literalText(session.mode)).append(",")
        sb.append(CsvCell.literalText(session.operatorNotes)).append("\n\n")

        // Records Table
        sb.append("Item #,Class ID,Confidence,Track ID,Type,X1,Y1,X2,Y2,SKU ID\n")
        records.forEachIndexed { index, record ->
            sb.append(index + 1).append(",")
            sb.append(record.classId).append(",")
            sb.append(String.format(Locale.US, "%.3f", record.confidence)).append(",")
            sb.append(record.trackId).append(",")
            sb.append(if (record.isManual) "MANUAL_ADD" else "AUTO_DETECT").append(",")
            sb.append(String.format(Locale.US, "%.1f", record.x1)).append(",")
            sb.append(String.format(Locale.US, "%.1f", record.y1)).append(",")
            sb.append(String.format(Locale.US, "%.1f", record.x2)).append(",")
            sb.append(String.format(Locale.US, "%.1f", record.y2)).append(",")
            sb.append(CsvCell.literalText(record.skuId ?: "")).append("\n")
        }

        return sb.toString()
    }

    fun writeSessionCsvToStream(
        session: InventorySession,
        records: List<ShelfScanRecord>,
        outputStream: OutputStream,
        zone: TimeZone = TimeZone.getDefault()
    ) {
        val csvContent = exportSessionToCsvString(session, records, zone)
        // Ensure raw bytes start with BOM
        outputStream.write(csvContent.toByteArray(StandardCharsets.UTF_8))
        outputStream.flush()
    }

}
