package com.dlin.focusaide.platform.ui.status

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class FocusAideStatusBarWidgetTest : BasePlatformTestCase() {
    fun testCompactTextCanBeShownAndCompletelyHiddenWithoutBranding() {
        val widget = FocusAideStatusBarWidget()

        widget.showText("A short passage")
        assertTrue(widget.component.isVisible)
        assertEquals("A short passage", widget.component.text)
        assertFalse(widget.component.text.contains("FocusAide"))

        widget.clear()
        assertFalse(widget.component.isVisible)
        assertEquals("", widget.component.text)
    }
}
