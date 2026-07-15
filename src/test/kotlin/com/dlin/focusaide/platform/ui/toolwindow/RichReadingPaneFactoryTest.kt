package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.platform.PageScrollResult
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import java.awt.Component
import java.awt.Container
import javax.swing.DefaultBoundedRangeModel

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

    fun testSwingToolWindowPagesItsViewportBeforeReportingAChapterBoundary() {
        val pane = SwingReadingPane()
        val scrollPane = requireNotNull(pane.component.descendants().filterIsInstance<JBScrollPane>().firstOrNull())
        scrollPane.setViewportView(null)
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 1_000)
        val results = mutableListOf<PageScrollResult>()

        pane.scrollPage(NavigationDirection.NEXT, results::add)
        assertEquals(PageScrollResult.SCROLLED, results.removeFirst())
        assertEquals(84, scrollPane.verticalScrollBar.value)

        scrollPane.verticalScrollBar.value = 900
        pane.scrollPage(NavigationDirection.NEXT, results::add)
        assertEquals(PageScrollResult.BOUNDARY, results.removeFirst())
        pane.dispose()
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

private fun Component.descendants(): Sequence<Component> = sequence {
    yield(this@descendants)
    if (this@descendants is Container) {
        components.forEach { child -> yieldAll(child.descendants()) }
    }
}
