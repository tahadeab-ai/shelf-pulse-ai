package com.shelfpulse.ai.nativebridge

internal fun isCompleteLiveRgbaPacket(raw: FloatArray): Boolean {
    // Exactly the current native wire format: one 10-float header plus 7 fields per detection.
    // Do not let truncation, invalid numbers or a missing reply masquerade as zero detections.
    if (raw.size < 10 || (raw.size - 10) % 7 != 0) return false
    return raw[0] == ((raw.size - 10) / 7).toFloat() && raw.all(Float::isFinite)
}
