package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ToolWindowViewportTest : BasePlatformTestCase() {
    fun testScrollFractionMapsToStableLocatorWithinRenderedSlice() {
        val chapter = SpineItemId("chapter")
        val slice = ReadingSlice(
            startInclusive = ReadingLocator(chapter, 100),
            endExclusive = ReadingLocator(chapter, 500),
            plainText = "text",
            richHtml = null,
            spineTitle = null,
            wholeBookProgress = 0.0,
        )

        assertEquals(ReadingLocator(chapter, 300), slice.locatorAtViewport(0.5))
    }

    fun testBottomScrollRemainsInsideTheRenderedChapter() {
        val chapter = SpineItemId("chapter")
        val slice = ReadingSlice(
            startInclusive = ReadingLocator(chapter, 100),
            endExclusive = ReadingLocator(chapter, 500),
            plainText = "text",
            richHtml = null,
            spineTitle = null,
            wholeBookProgress = 0.0,
        )

        assertEquals(ReadingLocator(chapter, 499), slice.locatorAtViewport(1.0))
    }

    fun testMalformedCrossChapterSliceCannotAdvanceAtTheBottom() {
        val firstChapter = SpineItemId("first")
        val slice = ReadingSlice(
            startInclusive = ReadingLocator(firstChapter, 100),
            endExclusive = ReadingLocator(SpineItemId("second"), 0),
            plainText = "text",
            richHtml = null,
            spineTitle = null,
            wholeBookProgress = 0.0,
        )

        assertEquals(ReadingLocator(firstChapter, 100), slice.locatorAtViewport(1.0))
    }
}
