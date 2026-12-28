package com.shelfpulse.ai.data.csv

/** CSV reports are intended for human inspection, not lossless restore.
 * Quote each textual cell and add a literal-text marker for common spreadsheet
 * formula prefixes. This is not a universal spreadsheet security boundary:
 * spreadsheet applications can interpret, strip or rewrite text markers.
 */
internal object CsvCell {
    private fun quote(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

    /** Preserve existing comma-separated encoding for fixed numeric/date text. */
    fun delimiterCell(value: String): String =
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r"))
            quote(value) else value

    fun literalText(value: String): String {
        val literal = if (needsLiteralMarker(value)) "'" + value else value
        // Quoting all textual fields also keeps alternate common separators,
        // embedded quotes and newlines inside a single displayed cell.
        return quote(literal)
    }

    private fun needsLiteralMarker(value: String): Boolean {
        var offset = 0
        while (offset < value.length) {
            val cp = Character.codePointAt(value, offset)
            // Leading controls can be stripped or treated as separators by
            // spreadsheet importers even when no formula follows.
            if (Character.isISOControl(cp)) return true
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp) &&
                Character.getType(cp) != Character.FORMAT.toInt()) {
                // Include full-width variants commonly recognized in localized
                // spreadsheets, and conservatively mark a Unicode minus sign.
                return cp == '='.code || cp == '+'.code || cp == '-'.code ||
                    cp == '@'.code || cp == '＝'.code || cp == '＋'.code ||
                    cp == '－'.code || cp == '＠'.code || cp == '−'.code
            }
            offset += Character.charCount(cp)
        }
        return false
    }
}
