package com.shelfpulse.ai.domain.model

import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/** Report presentation only. A null choice follows the device; epochs never change. */
internal object ReportTimeZone {
    private val ids = (ZoneId.getAvailableZoneIds() + setOf("UTC", "GMT")).toSortedSet()
    val availableIds: List<String> = ids.toList()

    fun isValid(id: String?): Boolean = id == null || id in ids
    fun decode(raw: String?): String? = raw?.takeIf { it in ids }

    fun resolve(raw: String?, device: TimeZone = TimeZone.getDefault()): TimeZone =
        decode(raw)?.let { TimeZone.getTimeZone(ZoneId.of(it)) } ?: device.clone() as TimeZone

    fun formatter(pattern: String, locale: Locale, zone: TimeZone): SimpleDateFormat =
        SimpleDateFormat(pattern, locale).apply { timeZone = zone.clone() as TimeZone }

    fun offsetLabel(zone: TimeZone, timestamp: Long): String {
        val minutes = zone.getOffset(timestamp) / 60_000
        val absMinutes = kotlin.math.abs(minutes)
        val sign = if (minutes < 0) "-" else "+"
        return String.format(Locale.US, "GMT%s%02d:%02d", sign, absMinutes / 60, absMinutes % 60)
    }
}
