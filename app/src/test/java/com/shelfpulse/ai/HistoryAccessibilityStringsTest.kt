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
        val english = readStrings("values")
        val arabic = readStrings("values-ar")

        for (key in listOf("history_delete_session", "view_photo", "dialog_view_photo", "btn_export_all_csv")) {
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
