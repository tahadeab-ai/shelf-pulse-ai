package com.shelfpulse.ai.domain.model

import java.math.BigDecimal

/** Optional stock and price fields use zero when blank; null means that the input is invalid. */
internal object InventoryNumberInput {
    fun editablePrice(price: Double): String =
        if (price.isFinite()) BigDecimal.valueOf(price).stripTrailingZeros().toPlainString()
        else price.toString()

    fun parseStock(input: String): Int? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return 0
        return normalize(trimmed, allowDecimalSeparator = false)?.toIntOrNull()
    }

    fun parsePrice(input: String): Double? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return 0.0
        val normalized = normalize(trimmed, allowDecimalSeparator = true) ?: return null
        val price = normalized.toDoubleOrNull() ?: return null
        if (!price.isFinite()) return null
        if (price == 0.0 && normalized.any { it in '1'..'9' }) return null // Underflow
        return price
    }

    private fun normalize(input: String, allowDecimalSeparator: Boolean): String? {
        val normalized = StringBuilder(input.length)
        var hasSeparator = false
        for (character in input) {
            val digit = character.digitToIntOrNull()
            if (digit != null) {
                normalized.append('0' + digit)
            } else if (allowDecimalSeparator && !hasSeparator && (character == '.' || character == '\u066B')) {
                normalized.append('.')
                hasSeparator = true
            } else {
                return null
            }
        }
        return normalized.toString()
    }
}
