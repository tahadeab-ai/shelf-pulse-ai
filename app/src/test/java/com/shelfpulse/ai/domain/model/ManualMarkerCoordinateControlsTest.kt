package com.shelfpulse.ai.domain.model

import org.junit.Assert.*
import org.junit.Test

class ManualMarkerCoordinateControlsTest {
    @Test fun parsesBoundedWholeNumbersAcrossSupportedDigits() {
        assertEquals(0f, parseManualMarkerCoordinate("0")!!, 0f)
        assertEquals(1f, parseManualMarkerCoordinate("10000")!!, 0f)
        assertEquals(.5f, parseManualMarkerCoordinate("٥٠٠٠")!!, 0f)
        assertEquals(.54f, parseManualMarkerCoordinate("۵۴۰۰")!!, 0f)
        for (bad in listOf("", "10001", "-1", "+1", "0.5", "1,00", " 1", "NaN", "000001", "١٢a", "١٠٠٠١")) {
            assertNull(parseManualMarkerCoordinate(bad))
        }
    }

    @Test fun coordinatesUseExistingAddRulesForAdjacentAndDuplicateGeometry() {
        val a = requireNotNull(parseManualMarkerCoordinate("5000"))
        val b = requireNotNull(parseManualMarkerCoordinate("5400"))
        val marker = DetectionResult(
            id = "marker-a", x1 = a - MANUAL_MARKER_HALF_SIZE, y1 = a - MANUAL_MARKER_HALF_SIZE,
            x2 = a + MANUAL_MARKER_HALF_SIZE, y2 = a + MANUAL_MARKER_HALF_SIZE,
            score = 0f, classId = 0, isManualMarker = true
        )
        assertEquals(ManualMarkerTap.Add, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(marker), b, a, 1200, 300))
        assertEquals(ManualMarkerTap.AlreadyMarked, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(marker), a, a, 1200, 300))
        assertEquals(ManualMarkerTap.AlreadyMarked, routeManualMarkerTap(ManualMarkerMode.ADD,
            listOf(marker.copy(isExcluded = true)), a, a, 1200, 300))
        assertEquals(ManualMarkerTap.Ignore, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(marker), b, a, 0, 300))
        assertEquals(ManualMarkerTap.Ignore, routeManualMarkerTap(ManualMarkerMode.ADD, listOf(marker), b, a, 1200, -1))
    }

    private fun manualMarkerAt(x: Float, y: Float): DetectionResult = DetectionResult(
        id = "fixture-marker",
        x1 = (x - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        y1 = (y - MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        x2 = (x + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        y2 = (y + MANUAL_MARKER_HALF_SIZE).coerceIn(0f, 1f),
        score = 0f,
        isManualMarker = true
    )

    @Test fun reviewPointRecoversOriginalAtExactAndNearImageEdges() {
        val corner = manualMarkerAt(0f, 1f)
        // The clipped box center is not the input point; the display must recover the latter.
        assertTrue(corner.centerX > 0f && corner.centerY < 1f)
        assertEquals(ManualMarkerReviewPoint(0, 10000), manualMarkerReviewPoint(corner))
        assertEquals(ManualMarkerReviewPoint(10000, 0), manualMarkerReviewPoint(manualMarkerAt(1f, 0f)))
        assertEquals(ManualMarkerReviewPoint(1, 9999), manualMarkerReviewPoint(manualMarkerAt(.0001f, .9999f)))
        assertEquals(ManualMarkerReviewPoint(250, 9750), manualMarkerReviewPoint(manualMarkerAt(.025f, .975f)))
        assertEquals(ManualMarkerReviewPoint(5000, 5400), manualMarkerReviewPoint(manualMarkerAt(.5f, .54f)))
        assertEquals(manualMarkerReviewPoint(corner), manualMarkerReviewPoint(corner.copy(isExcluded = true)))
    }

    @Test fun reviewPointRoundTripsEveryIntegerEntryUnitOnBothAxes() {
        for (unit in 0..10000) {
            val opposite = 10000 - unit
            val marker = manualMarkerAt(unit / 10000f, opposite / 10000f)
            assertEquals("Coordinate unit $unit", ManualMarkerReviewPoint(unit, opposite),
                manualMarkerReviewPoint(marker))
        }
    }

    @Test fun reviewPointRejectsInvalidOrNonManualGeometryWithoutInventingLocation() {
        val valid = manualMarkerAt(.5f, .5f)
        for (invalid in listOf(
            valid.copy(isManualMarker = false),
            valid.copy(x1 = Float.NaN),
            valid.copy(y2 = Float.POSITIVE_INFINITY),
            valid.copy(x1 = -.01f),
            valid.copy(y2 = 1.01f),
            valid.copy(x1 = .6f, x2 = .5f),
            valid.copy(x1 = .5f, x2 = .5f),
            valid.copy(x1 = 0f, x2 = 1f),
            valid.copy(x1 = .49f, x2 = .51f),
            valid.copy(x1 = 0f, x2 = .024f),
            valid.copy(y1 = .976f, y2 = 1f)
        )) {
            assertNull(manualMarkerReviewPoint(invalid))
        }
    }

    @Test fun reviewResolvesStableIdentityAndExactExpectedExclusion() {
        val a = DetectionResult(id = "a", x1 = .475f, y1 = .475f, x2 = .525f, y2 = .525f,
            score = 0f, classId = 0, isManualMarker = true)
        val b = a.copy(id = "b", x1 = .515f, x2 = .565f)
        assertEquals(0, resolveManualMarkerReview(listOf(a, b), "a", false))
        assertEquals(1, resolveManualMarkerReview(listOf(b, a.copy(isExcluded = true)), "a", true))
        assertNull(resolveManualMarkerReview(listOf(a.copy(isExcluded = true), b), "a", false))
        assertNull(resolveManualMarkerReview(listOf(b), "a", false))
        assertNull(resolveManualMarkerReview(listOf(a, a), "a", false))
        assertNull(resolveManualMarkerReview(listOf(a.copy(isManualMarker = false)), "a", false))
        assertNull(resolveManualMarkerReview(emptyList(), "a", false))
    }

    @Test fun staleDraftListOrDialogReceiptCannotEdit() {
        val a = DetectionResult(id = "a", x1 = .1f, y1 = .1f, x2 = .2f, y2 = .2f,
            score = 0f, classId = 0, isManualMarker = true)
        val old = Any()
        val next = Any()
        val detections = listOf(a)
        assertTrue(matchesManualMarkerEditSnapshot(2, 2, detections, detections, old, old, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 3, detections, detections, old, old, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 2, detections, listOf(a.copy(isExcluded = true)), old, old, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 2, detections, detections, old, next, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 2, detections, detections, old, null, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 2, detections, detections, null, next, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertTrue(matchesManualMarkerEditSnapshot(2, 2, detections, detections, null, null, ManualMarkerMode.ADD, ManualMarkerMode.ADD))
        assertFalse(matchesManualMarkerEditSnapshot(2, 2, detections, detections, old, old, ManualMarkerMode.ADD, ManualMarkerMode.REVIEW))
    }
}
