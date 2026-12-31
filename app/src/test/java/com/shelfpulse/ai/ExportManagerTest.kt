package com.shelfpulse.ai

import android.content.ContextWrapper
import com.google.common.truth.Truth.assertThat
import com.shelfpulse.ai.data.export.ExportManager
import com.shelfpulse.ai.data.export.MissingProofPhotoException
import com.shelfpulse.ai.domain.model.InventorySession
import com.shelfpulse.ai.domain.model.MANUAL_SNAP_MODE
import com.shelfpulse.ai.domain.model.ShelfScanRecord
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.assertThrows
import java.io.File
import java.util.TimeZone

class ExportManagerTest {

    @Test fun missingPhotoCannotBeSubstitutedWithCsv() {
        val context = ContextWrapper(null)
        val session = InventorySession(id = 7, shelfLocation = "Legacy", totalCount = 1, photoPath = null)
        assertThrows(MissingProofPhotoException::class.java) {
            ExportManager.exportAnnotatedImage(context, null, session, emptyList())
        }
    }

    @Test fun unreadablePhotoCannotBeSubstitutedWithCsv() {
        val absent = File(System.getProperty("java.io.tmpdir"), "shelfpulse-no-photo-${System.nanoTime()}.jpg")
        val session = InventorySession(id = 8, shelfLocation = "Legacy", totalCount = 0, photoPath = absent.absolutePath)
        assertThat(absent.exists()).isFalse()
        assertThrows(MissingProofPhotoException::class.java) {
            ExportManager.exportAnnotatedImage(ContextWrapper(null), null, session, emptyList())
        }
    }


    @Test fun manualPhotoExportHasNoAiConfidenceAndPreservesMode() {
        val session = InventorySession(id = 7, shelfLocation = "Manual shelf", totalCount = 1, mode = MANUAL_SNAP_MODE)
        val record = ShelfScanRecord(sessionId = 7, x1 = 0f, y1 = 0f, x2 = 0.1f, y2 = 0.1f,
            confidence = 0f, classId = 0, isManual = true)
        val json = JSONObject(ExportManager.generateJsonString(session, listOf(record)))
        assertThat(json.getJSONObject("session").getString("mode")).isEqualTo(MANUAL_SNAP_MODE)
        val metrics = json.getJSONObject("metrics")
        assertThat(metrics.getInt("autoCount")).isEqualTo(0)
        assertThat(metrics.getInt("manualCount")).isEqualTo(1)
        assertThat(metrics.isNull("avgConfidence")).isTrue()
        assertThat(ExportManager.generateCsvString(session, listOf(record))).contains(MANUAL_SNAP_MODE)
        assertThat(ExportManager.generateAllSessionsCsvString(listOf(session))).contains(MANUAL_SNAP_MODE)
    }

    @Test
    fun generateCsvString_prependsUtf8BomAndIncludesSkuMetrics() {
        val session = InventorySession(
            id = 101,
            timestamp = 1710000000000L,
            shelfLocation = "Aisle 3, Shelf B",
            totalCount = 24,
            mode = "SINGLE_640",
            operatorNotes = "Morning audit",
            barcode = "7622210449283",
            productName = "Oreo Original Cookies 154g",
            expectedStock = 30,
            unitPrice = 1.99
        )

        val records = listOf(
            ShelfScanRecord(
                id = 1,
                sessionId = 101,
                x1 = 0.1f,
                y1 = 0.2f,
                x2 = 0.3f,
                y2 = 0.4f,
                confidence = 0.94f,
                classId = 0,
                trackId = 1,
                isManual = false
            ),
            ShelfScanRecord(
                id = 2,
                sessionId = 101,
                x1 = 0.35f,
                y1 = 0.2f,
                x2 = 0.55f,
                y2 = 0.4f,
                confidence = 1.0f,
                classId = 0,
                trackId = -1,
                isManual = true
            )
        )

        val csv = ExportManager.generateCsvString(session, records)

        // Verify UTF-8 BOM
        assertThat(csv.startsWith("\uFEFF")).isTrue()

        // Verify Header and Summary fields
        assertThat(csv).contains("Session ID,Timestamp,Shelf Location,Front Facings,Depth Multiplier,Total Count,Mode,Barcode,Product Name,Expected Stock,Variance,Unit Price,Total Value,Operator Notes")
        assertThat(csv).contains("101,")
        assertThat(csv).contains("\"Aisle 3, Shelf B\"")
        assertThat(csv).contains("7622210449283")
        assertThat(csv).contains("Oreo Original Cookies 154g")
        assertThat(csv).contains(",30,")
        // Variance: 24 - 30 = -6
        assertThat(csv).contains(",-6,")
        // Unit Price: 1.99
        assertThat(csv).contains("1.99")
        // Total Value: 24 * 1.99 = 47.76
        assertThat(csv).contains("47.76")

        // Verify Itemized Records
        assertThat(csv).contains("Item #,Class ID,Confidence,Track ID,Type,X1,Y1,X2,Y2,SKU ID")
        assertThat(csv).contains("AUTO_DETECT")
        assertThat(csv).contains("MANUAL_ADD")
    }

    @Test
    fun generateJsonString_dateIsoUsesUtcRegardlessOfDeviceTimeZone() {
        val timestamp = 1710000000123L
        val session = InventorySession(
            id = 203,
            timestamp = timestamp,
            shelfLocation = "Manual shelf",
            totalCount = 0,
            mode = MANUAL_SNAP_MODE
        )
        val originalZone = TimeZone.getDefault()
        try {
            for (zoneId in listOf("Asia/Aden", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                assertThat(TimeZone.getDefault().id).isEqualTo(zoneId)
                val root = JSONObject(ExportManager.generateJsonString(session, emptyList()))
                val sessionJson = root.getJSONObject("session")
                assertThat(root.getString("schemaVersion")).isEqualTo("2.1")
                assertThat(sessionJson.getLong("timestamp")).isEqualTo(timestamp)
                assertThat(sessionJson.getString("dateIso")).isEqualTo("2024-03-09T16:00:00.123Z")
                assertThat(sessionJson.getString("mode")).isEqualTo(MANUAL_SNAP_MODE)
            }
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test
    fun generateJsonString_producesStandardizedJsonWithEnterpriseKeys() {
        val session = InventorySession(
            id = 202,
            timestamp = 1710000000000L,
            shelfLocation = "Beverages Bay 2",
            totalCount = 15,
            mode = "SAHI_2X2",
            operatorNotes = "Restocked cooler",
            barcode = "5449000000996",
            productName = "Coca-Cola 330ml Can",
            expectedStock = 12,
            unitPrice = 1.25,
            durationMs = 4500,
            rawBoxCount = 18,
            mergedBoxCount = 15,
            tileCount = 4
        )

        val records = listOf(
            ShelfScanRecord(
                id = 11,
                sessionId = 202,
                x1 = 0.05f,
                y1 = 0.10f,
                x2 = 0.25f,
                y2 = 0.35f,
                confidence = 0.88f,
                classId = 0,
                trackId = 5,
                isManual = false
            )
        )

        val jsonString = ExportManager.generateJsonString(session, records)
        val root = JSONObject(jsonString)

        assertThat(root.getString("schemaVersion")).isEqualTo("2.1")
        assertThat(root.getString("generator")).contains("ShelfPulse AI")

        // Session block
        val sessionObj = root.getJSONObject("session")
        assertThat(sessionObj.getLong("id")).isEqualTo(202L)
        assertThat(sessionObj.getString("shelfLocation")).isEqualTo("Beverages Bay 2")
        assertThat(sessionObj.getInt("frontFacings")).isEqualTo(15)
        assertThat(sessionObj.getInt("depthMultiplier")).isEqualTo(1)
        assertThat(sessionObj.getInt("totalCount")).isEqualTo(15)
        assertThat(sessionObj.getString("mode")).isEqualTo("SAHI_2X2")
        assertThat(sessionObj.getInt("tileCount")).isEqualTo(4)

        // SKU block
        val skuObj = root.getJSONObject("sku")
        assertThat(skuObj.getString("barcode")).isEqualTo("5449000000996")
        assertThat(skuObj.getString("productName")).isEqualTo("Coca-Cola 330ml Can")
        assertThat(skuObj.getInt("expectedStock")).isEqualTo(12)
        assertThat(skuObj.getInt("countedStock")).isEqualTo(15)
        assertThat(skuObj.getInt("variance")).isEqualTo(3) // 15 - 12 = +3
        assertThat(skuObj.getDouble("unitPrice")).isEqualTo(1.25)
        assertThat(skuObj.getDouble("totalValue")).isEqualTo(18.75) // 15 * 1.25

        // Metrics block
        val metricsObj = root.getJSONObject("metrics")
        assertThat(metricsObj.getInt("totalCount")).isEqualTo(15)
        assertThat(metricsObj.getInt("autoCount")).isEqualTo(1)
        assertThat(metricsObj.getInt("manualCount")).isEqualTo(0)

        // Detections array
        val detectionsArr = root.getJSONArray("detections")
        assertThat(detectionsArr.length()).isEqualTo(1)
        val firstDet = detectionsArr.getJSONObject(0)
        assertThat(firstDet.getDouble("confidence")).isWithin(0.001).of(0.88)
        assertThat(firstDet.getString("skuId")).isEqualTo("5449000000996")
    }

    @Test
    fun generateAllSessionsCsvString_prependsUtf8BomAndIncludesAllSessions() {
        val session1 = InventorySession(
            id = 1,
            timestamp = 1710000000000L,
            shelfLocation = "Aisle 1 - Dairy",
            totalCount = 30,
            depthMultiplier = 2,
            mode = "SNAP_VERIFY_SAHI_2X2",
            barcode = "1111111111111",
            productName = "Whole Milk 1L",
            expectedStock = 25,
            unitPrice = 1.50,
            syncStatus = "SYNCED"
        )
        val session2 = InventorySession(
            id = 2,
            timestamp = 1710001000000L,
            shelfLocation = "Aisle 2 - Bakery",
            totalCount = 10,
            depthMultiplier = 1,
            mode = "SINGLE_640",
            barcode = "2222222222222",
            productName = "Sourdough Bread",
            expectedStock = 12,
            unitPrice = 3.00,
            syncStatus = "LOCAL_ONLY"
        )

        val csv = ExportManager.generateAllSessionsCsvString(listOf(session1, session2))

        // 1. Verify UTF-8 BOM
        assertThat(csv.startsWith("\uFEFF")).isTrue()

        // 2. Verify Header
        assertThat(csv).contains("Session ID,Date,Shelf/Aisle,Barcode,Product Name,Front Facings,Depth,Total Units,Expected,Variance,Unit Price,Total Value,Sync Status")

        // 3. Verify Session 1 row and totals
        assertThat(csv).contains("1,")
        assertThat(csv).contains("Aisle 1 - Dairy")
        assertThat(csv).contains("1111111111111")
        assertThat(csv).contains("Whole Milk 1L")
        assertThat(csv).contains(",15,2,30,25,5,1.50,45.00,\"SYNCED\"")

        // 4. Verify Session 2 row and totals
        assertThat(csv).contains("2,")
        assertThat(csv).contains("Aisle 2 - Bakery")
        assertThat(csv).contains("2222222222222")
        assertThat(csv).contains("Sourdough Bread")
        assertThat(csv).contains(",10,1,10,12,-2,3.00,30.00,\"LOCAL_ONLY\"")
    }

    @Test fun spreadsheetFormulaLikeTextIsLiteralInBothActualCsvReports() {
        val plain = InventorySession(id = 42, timestamp = 1710000000000L,
            shelfLocation = "رف A", totalCount = 2, expectedStock = 5, unitPrice = 1.25)
        val record = ShelfScanRecord(sessionId = 42, x1 = 0.1f, y1 = 0.2f, x2 = 0.3f, y2 = 0.4f,
            confidence = 0f, classId = 0, trackId = -1, isManual = true)
        val baselineSingle = csvRows(ExportManager.generateCsvString(plain, listOf(record)))
        val baselineAll = csvRows(ExportManager.generateAllSessionsCsvString(listOf(plain)))
        val formulaLike = listOf(
            "=1+1", "+7", "-7", "@literal", "  =1+1", "\u00A0+7", "\u200F-7",
            "\u200B@literal", "\uFEFF=1+1", "\tordinary", "\rordinary", "\nordinary",
            "\u0001ordinary", "＝1+1", "＋7", "－7", "＠literal", "−7",
            "=1+1; \"quoted\"\nnext"
        )
        for (raw in formulaLike) {
            val session = plain.copy(shelfLocation = raw, barcode = raw, productName = raw,
                operatorNotes = raw, mode = raw, syncStatus = raw)
            val records = listOf(record.copy(skuId = raw), record.copy(skuId = null))
            val single = csvRows(ExportManager.generateCsvString(session, records))
            val bulk = csvRows(ExportManager.generateAllSessionsCsvString(listOf(session)))
            assertThat(single[1].size).isEqualTo(14)
            assertThat(bulk[1].size).isEqualTo(14)
            assertThat(single.size).isEqualTo(6)
            assertThat(bulk.size).isEqualTo(2)
            for (column in listOf(2, 6, 7, 8, 13))
                assertThat(single[1][column]).isEqualTo("'" + raw)
            for (column in listOf(2, 3, 4, 12, 13))
                assertThat(bulk[1][column]).isEqualTo("'" + raw)
            assertThat(single[4].size).isEqualTo(10)
            assertThat(single[5].size).isEqualTo(10)
            assertThat(single[4][9]).isEqualTo("'" + raw)
            assertThat(single[5][9]).isEqualTo("'" + raw) // barcode fallback
            for (column in listOf(0, 1, 3, 4, 5, 9, 10, 11, 12))
                assertThat(single[1][column]).isEqualTo(baselineSingle[1][column])
            for (column in listOf(0, 1, 5, 6, 7, 8, 9, 10, 11))
                assertThat(bulk[1][column]).isEqualTo(baselineAll[1][column])
            assertThat(single[1][10]).isEqualTo("-3")
            assertThat(single[4][3]).isEqualTo("-1")
            val json = JSONObject(ExportManager.generateJsonString(session, records))
            assertThat(json.getJSONObject("session").getString("shelfLocation")).isEqualTo(raw)
            assertThat(json.getJSONObject("session").getString("operatorNotes")).isEqualTo(raw)
            assertThat(json.getJSONObject("sku").getString("barcode")).isEqualTo(raw)
            assertThat(json.getJSONArray("detections").getJSONObject(0).getString("skuId")).isEqualTo(raw)
        }
    }

    @Test fun quotedOrdinaryMultilingualTextAndSeparatorsRemainExactCells() {
        val text = "رف A; 2, \"اسم المنتج\"\nملاحظة + عادية"
        val session = InventorySession(id = 1, timestamp = 1710000000000L,
            shelfLocation = text, totalCount = 1, barcode = "00123", productName = text,
            operatorNotes = text, mode = MANUAL_SNAP_MODE)
        val record = ShelfScanRecord(sessionId = 1, x1 = 0f, y1 = 0f, x2 = 0.1f, y2 = 0.1f,
            confidence = 0f, classId = 0, isManual = true, skuId = text)
        val csv = ExportManager.generateCsvString(session, listOf(record))
        val bulkCsv = ExportManager.generateAllSessionsCsvString(listOf(session))
        assertThat(csv.startsWith("\uFEFF")).isTrue()
        assertThat(bulkCsv.startsWith("\uFEFF")).isTrue()
        assertThat(csv).contains("\"رف A; 2, \"\"اسم المنتج\"\"\nملاحظة + عادية\"")
        val rows = csvRows(csv)
        assertThat(rows[1][2]).isEqualTo(text)
        assertThat(rows[1][7]).isEqualTo("00123")
        assertThat(rows[1][8]).isEqualTo(text)
        assertThat(rows[1][13]).isEqualTo(text)
        assertThat(rows[4].size).isEqualTo(10)
        assertThat(rows[4][9]).isEqualTo(text)
        assertThat(csvRows(bulkCsv)[1][2]).isEqualTo(text)
        assertThat(csvRows(bulkCsv)[1][4]).isEqualTo(text)
    }

    // Independent comma-separated parser, including doubled quotes and embedded
    // line breaks; assert cell content/shape, not spreadsheet execution.
    private fun csvRows(csv: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val cell = StringBuilder()
        val data = csv.removePrefix("\uFEFF")
        var inQuotes = false
        var index = 0
        while (index < data.length) {
            val c = data[index++]
            when {
                c == '"' && inQuotes && index < data.length && data[index] == '"' -> {
                    cell.append('"'); index++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ',' && !inQuotes -> { row.add(cell.toString()); cell.clear() }
                c == '\n' && !inQuotes -> {
                    row.add(cell.toString()); cell.clear()
                    rows.add(row.toList()); row.clear()
                }
                else -> cell.append(c)
            }
        }
        check(!inQuotes && cell.isEmpty() && row.isEmpty())
        return rows
    }
}
