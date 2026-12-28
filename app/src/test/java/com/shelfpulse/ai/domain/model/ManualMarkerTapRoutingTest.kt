package com.shelfpulse.ai.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ManualMarkerTapRoutingTest {
    private fun marker(x: Float, y: Float, excluded: Boolean = false) = DetectionResult(
        x1 = (x - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        y1 = (y - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        x2 = (x + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        y2 = (y + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        score = 0f, isManualMarker = true, isExcluded = excluded
    )

    @Test fun adjacentFacingDoesNotToggleFirstMarkerInAddMode() {
        val first = marker(.50f, .50f)
        assertEquals(ManualMarkerTap.Add, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(first), .54f, .50f))
        val both = listOf(first, marker(.54f, .50f))
        assertEquals(ManualMarkerTap.Toggle(0), routeManualMarkerTap(ManualMarkerMode.REVIEW, both, .50f, .50f))
        assertEquals(ManualMarkerTap.Toggle(1), routeManualMarkerTap(ManualMarkerMode.REVIEW, both, .54f, .50f))
    }

    @Test fun exactDuplicateDoesNotChangeCountIncludingExcludedAndClippedMarkers() {
        for (excluded in listOf(false, true)) {
            val existing = marker(.50f, .50f, excluded)
            assertEquals(ManualMarkerTap.AlreadyMarked, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(existing), .50f, .50f))
            assertEquals(ManualMarkerTap.Toggle(0), routeManualMarkerTap(ManualMarkerMode.REVIEW, listOf(existing), .50f, .50f))
        }
        val edge = marker(0f, 1f)
        assertEquals(ManualMarkerTap.AlreadyMarked, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(edge), 0f, 1f))
        assertEquals(ManualMarkerTap.Add, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(edge), .01f, 1f))
    }

    @Test fun reviewIgnoresEmptyAndNonManualDetectionsAndNeverAdds() {
        val automatic = marker(.7f, .7f).copy(isManualMarker = false)
        val manual = marker(.1f, .1f)
        assertEquals(ManualMarkerTap.Ignore, routeManualMarkerTap(ManualMarkerMode.REVIEW, listOf(automatic, manual), .7f, .7f))
        assertEquals(ManualMarkerTap.Ignore, routeManualMarkerTap(ManualMarkerMode.REVIEW, listOf(manual), .9f, .9f))
        assertEquals(ManualMarkerTap.Add, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(automatic), .7f, .7f))
    }

    @Test fun invalidCoordinatesNeverProduceAction() {
        for (mode in ManualMarkerMode.entries) {
            for (x in listOf(Float.NaN, Float.POSITIVE_INFINITY, -.01f, 1.01f)) {
                assertEquals(ManualMarkerTap.Ignore, routeManualMarkerTap(mode, emptyList(), x, .5f))
            }
        }
    }
}
