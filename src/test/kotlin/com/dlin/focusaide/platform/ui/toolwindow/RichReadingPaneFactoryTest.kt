package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RichReadingPaneFactoryTest : BasePlatformTestCase() {
    fun testUnsupportedJcefUsesReadableSwingFallback() {
        val pane = RichReadingPaneFactory.create(jcefSupported = false)
        val locator = ReadingLocator(SpineItemId("chapter"), 0)

        assertTrue(pane is SwingReadingPane)
        pane.render(ReadingSlice(locator, locator, "Fallback text", null, null, 0.0))
        assertTrue((pane as SwingReadingPane).displayedText().contains("Fallback text"))

        pane.dispose()
    }
}
