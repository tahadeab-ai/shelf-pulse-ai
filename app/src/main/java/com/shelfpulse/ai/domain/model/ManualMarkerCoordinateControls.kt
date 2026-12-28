package com.shelfpulse.ai.domain.model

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
