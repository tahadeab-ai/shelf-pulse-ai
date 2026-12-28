package com.shelfpulse.ai

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class HistoryAccessibilityStringsTest {
    @Test
    fun historyActionLabelsAreAvailableInEnglishAndArabic() {
        assertLocalizedLabels(listOf("history_delete_session", "view_photo", "dialog_view_photo", "btn_export_all_csv"))
    }

    @Test
    fun liveScanActionLabelsAreAvailableInEnglishAndArabic() {
        assertLocalizedLabels(listOf(
            "scan_replace_linked_sku",
            "scan_clear_linked_sku",
            "scan_show_threshold_controls",
            "scan_hide_threshold_controls"
        ))
    }

    @Test
    fun compactNavigationDestinationLabelsAreTranslatedAndDistinct() {
        val keys = listOf("tab_snap_verify_compact", "tab_live_scan_compact", "tab_video_audit_compact",
            "tab_history_compact")
        assertLocalizedLabels(keys)
        for (qualifier in listOf("values", "values-ar")) {
            val translations = readStrings(qualifier)
            val labels = keys.map { translations.getValue(it) }
            assertTrue("Compact labels must be visually distinct in $qualifier", labels.toSet().size == keys.size)
            assertTrue("Compact labels must be single words in $qualifier",
                labels.all { label -> label.none(Char::isWhitespace) })
        }
    }

    @Test
    fun inventoryNumericHintsAndErrorsAreAvailableInEnglishAndArabic() {
        assertLocalizedLabels(listOf(
            "hint_expected_stock_number",
            "hint_unit_price_number",
            "error_expected_stock_number",
            "error_unit_price_number"
        ))
    }

    private fun assertLocalizedLabels(keys: List<String>) {
        val english = readStrings("values")
        val arabic = readStrings("values-ar")

        for (key in keys) {
            assertTrue("Missing English label for $key", !english[key].isNullOrBlank())
            assertTrue("Missing Arabic label for $key", !arabic[key].isNullOrBlank())
            assertNotEquals("Arabic label should be translated for $key", english[key], arabic[key])
        }
    }

    private fun readStrings(qualifier: String): Map<String, String> {
        val path = "src/main/res/$qualifier/strings.xml"
        val file = listOf(File(path), File("app", path)).first { it.isFile }
        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(file).getElementsByTagName("string")
        return (0 until strings.length).associate { index ->
            val element = strings.item(index) as Element
            element.getAttribute("name") to element.textContent.trim()
        }
    }
}
