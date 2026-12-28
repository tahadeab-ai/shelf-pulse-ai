package com.shelfpulse.ai.ui

/**
 * Keep the ordinary destination names when space permits. With four equal-width
 * bottom destinations, use short localized labels below a conservative
 * width-to-font-scale budget. Never override the user's text scale.
 */
internal fun useCompactNavigationLabels(widthDp: Int, fontScale: Float): Boolean =
    widthDp > 0 && fontScale.isFinite() && fontScale > 0f &&
        widthDp / fontScale < 260f
