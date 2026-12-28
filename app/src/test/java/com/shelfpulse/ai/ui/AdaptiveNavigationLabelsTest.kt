package com.shelfpulse.ai.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveNavigationLabelsTest {
    @Test
    fun ordinaryPhoneAndTabletKeepFullLabels() {
        assertFalse(useCompactNavigationLabels(360, 1f))
        assertFalse(useCompactNavigationLabels(360, 1.3f))
        assertFalse(useCompactNavigationLabels(480, 1f))
        assertFalse(useCompactNavigationLabels(600, 2f))
        assertFalse(useCompactNavigationLabels(520, 2f))
    }

    @Test
    fun compactWindowOrLargerTextUsesShortLabels() {
        assertTrue(useCompactNavigationLabels(360, 1.5f))
        assertTrue(useCompactNavigationLabels(360, 2f))
        assertTrue(useCompactNavigationLabels(400, 2f))
        assertTrue(useCompactNavigationLabels(320, 1.3f))
        assertTrue(useCompactNavigationLabels(259, 1f))
        assertTrue(useCompactNavigationLabels(519, 2f))
    }

    @Test
    fun invalidConfigurationKeepsExistingLabels() {
        assertFalse(useCompactNavigationLabels(0, 2f))
        assertFalse(useCompactNavigationLabels(-10, 2f))
        assertFalse(useCompactNavigationLabels(360, 0f))
        assertFalse(useCompactNavigationLabels(360, Float.NaN))
        assertFalse(useCompactNavigationLabels(360, Float.POSITIVE_INFINITY))
    }
}
