package com.shelfpulse.ai.domain.model

import kotlin.math.abs

/** Explicit manual-only interaction. Weighted detection keeps its original tap routing. */
enum class ManualMarkerMode { ADD, REVIEW }

internal const val MANUAL_MARKER_HALF_SIZE = 0.025f
private const val SAME_POINT_EPSILON = 0.000001f

internal sealed interface ManualMarkerTap {
    data object Add : ManualMarkerTap
    data object AlreadyMarked : ManualMarkerTap
    data object Ignore : ManualMarkerTap
    data class Toggle(val index: Int) : ManualMarkerTap
}

/** Add never toggles. Review chooses the nearest eligible marker, not a
 * neighboring marker drawn last. Identical geometry cannot add a duplicate. */
internal fun routeManualMarkerTap(
    mode: ManualMarkerMode,
    detections: List<DetectionResult>,
    x: Float,
    y: Float,
    frameWidth: Int,
    frameHeight: Int
): ManualMarkerTap {
    if (frameWidth <= 0 || frameHeight <= 0) return ManualMarkerTap.Ignore
    if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return ManualMarkerTap.Ignore
    if (mode == ManualMarkerMode.ADD) {
        val left = (x - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f)
        val top = (y - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f)
        val right = (x + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f)
        val bottom = (y + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f)
        val existing = detections.any { marker ->
            marker.isManualMarker &&
                abs(marker.x1 - left) <= SAME_POINT_EPSILON &&
                abs(marker.y1 - top) <= SAME_POINT_EPSILON &&
                abs(marker.x2 - right) <= SAME_POINT_EPSILON &&
                abs(marker.y2 - bottom) <= SAME_POINT_EPSILON
        }
        return if (existing) ManualMarkerTap.AlreadyMarked else ManualMarkerTap.Add
    }
    val nearest = detections.indices.reversed().filter { index ->
        val marker = detections[index]
        marker.isManualMarker && marker.containsPoint(x, y, tolerance = MANUAL_MARKER_HALF_SIZE)
    }.minByOrNull { index ->
        val marker = detections[index]
        // Fit scaling and uniform zoom preserve pixel-space distance ordering.
        val dx = (x.toDouble() - marker.centerX) * frameWidth
        val dy = (y.toDouble() - marker.centerY) * frameHeight
        dx * dx + dy * dy
    }
    return nearest?.let { ManualMarkerTap.Toggle(it) } ?: ManualMarkerTap.Ignore
}
