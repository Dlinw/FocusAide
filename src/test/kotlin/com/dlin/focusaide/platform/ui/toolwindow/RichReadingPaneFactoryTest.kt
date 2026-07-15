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

    fun testReaderDocumentNavigationIsAllowedWithoutAllowingArbitraryFiles() {
        val firstPane = ReaderDocumentUrls("pane-a")
        val secondPane = ReaderDocumentUrls("pane-b")
        val firstRender = firstPane.next()
        val secondRender = firstPane.next()

        assertFalse("The first reader document was blocked", block(firstRender, firstPane))
        assertFalse("The next reader document was blocked", block(secondRender, firstPane))
        assertFalse("The initial empty document was blocked", block("about:blank", firstPane))
        assertFalse("Consecutive renders reused a URL", firstRender == secondRender)
        assertTrue(block(secondPane.next(), firstPane))
        assertTrue(block("$firstRender?unexpected=true", firstPane))
        assertTrue(block("$firstRender#unexpected", firstPane))
        assertTrue(block("file:///etc/passwd", firstPane))
        assertTrue(block("https://example.com", firstPane))
        assertTrue(block("javascript:alert(1)", firstPane))
        assertTrue(block("data:text/html,untrusted", firstPane))

        assertTrue(block(firstRender, firstPane, isMainFrame = false))
        assertTrue(block(firstRender, firstPane, userGesture = true))
        assertTrue(block(firstRender, firstPane, isRedirect = true))
    }

    private fun block(
        url: String,
        documentUrls: ReaderDocumentUrls,
        isMainFrame: Boolean = true,
        userGesture: Boolean = false,
        isRedirect: Boolean = false,
    ): Boolean = shouldBlockReaderNavigation(
        rawUrl = url,
        isMainFrame = isMainFrame,
        userGesture = userGesture,
        isRedirect = isRedirect,
        isReaderDocument = documentUrls::owns,
        onInternalLink = {},
        onExternalLink = {},
    )
}
