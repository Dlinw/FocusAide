package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice

/**
 * Converts a scrollbar position into a locator inside the rendered chapter.
 * Reading locators use a half-open range, so the bottom of a chapter maps to
 * its last code point rather than the next chapter's start.
 */
internal fun ReadingSlice.locatorAtViewport(rawFraction: Double): ReadingLocator {
    val fraction = rawFraction.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
    val start = startInclusive
    val end = endExclusive
    if (start.spineItemId != end.spineItemId) return start

    val distance = end.normalizedCodePointOffset - start.normalizedCodePointOffset
    if (distance <= 0) return start
    val maximumDistance = distance - 1
    val distanceIntoChapter = (distance * fraction).toLong().coerceAtMost(maximumDistance)
    return ReadingLocator(
        spineItemId = start.spineItemId,
        normalizedCodePointOffset = start.normalizedCodePointOffset + distanceIntoChapter,
    )
}
