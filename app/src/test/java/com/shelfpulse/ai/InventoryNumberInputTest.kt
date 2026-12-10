package com.shelfpulse.ai

import com.shelfpulse.ai.domain.model.InventoryNumberInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InventoryNumberInputTest {
    @Test
    fun blankOptionalFieldsStillDefaultToZero() {
        listOf("", " ", "\t").forEach {
            assertEquals(0, InventoryNumberInput.parseStock(it))
            assertEquals(0.0, InventoryNumberInput.parsePrice(it) ?: Double.NaN, 0.0)
        }
    }

    @Test
    fun stockParsesLatinArabicAndPersianDigits() {
        listOf("24", "٢٤", "۲۴", " ٢4 ").forEach {
            assertEquals(24, InventoryNumberInput.parseStock(it))
        }
        assertEquals(Int.MAX_VALUE, InventoryNumberInput.parseStock("٢١٤٧٤٨٣٦٤٧"))
    }

    @Test
    fun stockRejectsFractionalNegativeMalformedAndOutOfRangeValues() {
        listOf("2.4", "٢٫٤", "-1", "+1", "1a2", "1 000", "١٬٠٠٠", "2147483648", "٢١٤٧٤٨٣٦٤٨").forEach {
            assertNull("Invalid stock: $it", InventoryNumberInput.parseStock(it))
        }
    }

    @Test
    fun priceParsesArabicDecimalWithoutDroppingTheFraction() {
        listOf("1.50", "١٫٥٠", "۱٫۵۰", " ١.5 ").forEach {
            assertEquals(1.5, InventoryNumberInput.parsePrice(it) ?: Double.NaN, 0.0)
        }
        assertEquals(0.5, InventoryNumberInput.parsePrice("٫٥") ?: Double.NaN, 0.0)
        assertEquals(12.0, InventoryNumberInput.parsePrice("١٢٫") ?: Double.NaN, 0.0)
        assertEquals(0.0, InventoryNumberInput.parsePrice("٠٫٠٠") ?: Double.NaN, 0.0)
    }

    @Test
    fun reopeningStoredDecimalPricesDoesNotIntroduceScientificNotation() {
        listOf(0.00001, 1.5, 1.0e15).forEach { price ->
            val editable = InventoryNumberInput.editablePrice(price)
            assertEquals(price, InventoryNumberInput.parsePrice(editable) ?: Double.NaN, 0.0)
        }
    }

    @Test
    fun priceRejectsMalformedGroupedAndNonFiniteValues() {
        listOf("٫", "١٫٢.٣", "1,50", "1,000", "١٬٠٠٠", "-1.50", "1e2", "NaN", "Infinity", "9".repeat(400)).forEach {
            assertNull("Invalid price: $it", InventoryNumberInput.parsePrice(it))
        }
        assertNull(InventoryNumberInput.parsePrice("0." + "0".repeat(400) + "1"))
    }
}
