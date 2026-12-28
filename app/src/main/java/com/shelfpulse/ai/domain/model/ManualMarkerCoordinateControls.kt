package com.shelfpulse.ai.domain.model

import kotlin.math.abs
import kotlin.math.roundToInt

/** Integer coordinates in 1/10000 of the image, independent of UI layout direction. */
internal fun parseManualMarkerCoordinate(raw: String): Float? {
    if (raw.length !in 1..5) return null
    var value = 0
    for (char in raw) {
        val digit = when (char) {
            in '0'..'9' -> char - '0'
            in '\u0660'..'\u0669' -> char - '\u0660'
            in '\u06F0'..'\u06F9' -> char - '\u06F0'
            else -> return null
        }
        value = value * 10 + digit
    }
    return if (value <= 10000) value / 10000f else null
}

/** The manual marker's original point, in the same 0–10000 units as coordinate entry. */
internal data class ManualMarkerReviewPoint(val x: Int, val y: Int)

// Float round-trip allowance, far smaller than one displayed coordinate unit (0.0001).
private const val MARKER_BOUNDS_ROUND_TRIP_EPSILON = 0.0000001f

/**
 * Manual markers are created as a constant-half-size box clipped to the image.
 * The visible box midpoint shifts at an edge. Because its full extent is less
 * than the image width/height, at least one end is not clipped and recovers the
 * original point. Reject bounds that cannot round-trip to that exact shape
 * (within Float precision), rather than display a guessed coordinate.
 */
internal fun manualMarkerReviewPoint(marker: DetectionResult): ManualMarkerReviewPoint? {
    if (!marker.isManualMarker) return null

    fun originalAxis(lower: Float, upper: Float): Float? {
        if (!lower.isFinite() || !upper.isFinite() ||
            lower !in 0f..1f || upper !in 0f..1f || lower >= upper) return null
        val half = MANUAL_MARKER_HALF_SIZE
        val point = if (lower == 0f) upper - half else lower + half
        if (!point.isFinite() || point !in 0f..1f) return null
        val expectedLower = (point - half).coerceIn(0f, 1f)
        val expectedUpper = (point + half).coerceIn(0f, 1f)
        if (abs(expectedLower - lower) > MARKER_BOUNDS_ROUND_TRIP_EPSILON ||
            abs(expectedUpper - upper) > MARKER_BOUNDS_ROUND_TRIP_EPSILON) return null
        return point
    }

    val x = originalAxis(marker.x1, marker.x2) ?: return null
    val y = originalAxis(marker.y1, marker.y2) ?: return null
    return ManualMarkerReviewPoint((x * 10000f).roundToInt(), (y * 10000f).roundToInt())
}

/** Resolve the exact displayed marker, not a nearby canvas hit. */
internal fun resolveManualMarkerReview(
    detections: List<DetectionResult>,
    markerId: String,
    expectedExcluded: Boolean
): Int? {
    val indices = detections.indices.filter { detections[it].id == markerId }
    val index = indices.singleOrNull() ?: return null
    return index.takeIf {
        detections[it].isManualMarker && detections[it].isExcluded == expectedExcluded
    }
}

/** UI admission must match the exact rendered draft and one-shot dialog token. */
internal fun matchesManualMarkerEditSnapshot(
    renderedGeneration: Long,
    currentGeneration: Long,
    renderedDetections: List<DetectionResult>,
    currentDetections: List<DetectionResult>,
    expectedDialogTicket: Any?,
    currentDialogTicket: Any?,
    renderedMode: ManualMarkerMode,
    currentMode: ManualMarkerMode
): Boolean = renderedGeneration == currentGeneration &&
    renderedDetections == currentDetections &&
    expectedDialogTicket === currentDialogTicket && renderedMode == currentMode
