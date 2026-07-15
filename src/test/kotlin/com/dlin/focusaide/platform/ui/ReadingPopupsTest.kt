package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowId
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.ArrayDeque
import javax.swing.DefaultBoundedRangeModel
import javax.swing.ImageIcon
import javax.swing.JEditorPane
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.ImageView

class ReadingPopupsTest : BasePlatformTestCase() {
    fun testCompletionRowsFitThePopupAndDoNotUseHoverExpansion() {
        val paragraph = "当人们学习设计技术时，各种可能性会令他们兴奋不已，然而真实项目的错综复杂又会让这些内容难以完整显示。"
        val text = paragraph.repeat(8) +
            " Object-Oriented-Projects-With-An-Intentionally-Long-Unbroken-English-Identifier END_MARKER"
        val list = ReadingPopups.completionList(text)
        val metrics = list.getFontMetrics(list.font)
        val rows = (0 until list.model.size).map(list.model::getElementAt)

        assertTrue("Completion did not produce readable rows", rows.size > 1)
        assertTrue("Completion silently discarded rows beyond the visible viewport", rows.size > 8)
        assertTrue("Completion discarded the end of its slice", rows.joinToString(" ").contains("END_MARKER"))
        assertTrue(
            "Completion still contains an overflowing row: $rows",
            rows.all { metrics.stringWidth(it) <= JBUI.scale(440) },
        )
        assertFalse(
            "Completion still exposes clipped rows through hover expansion",
            list.expandableItemsHandler.isEnabled,
        )
    }

    fun testDocumentationDoesNotExposePublicationCssAsVisibleText() {
        val pane = renderDocumentation(
            """
            <div class="focusaide-publication">
              <style>.focusaide-publication p{text-align:center}</style>
              <p>Readable paragraph</p>
            </div>
            """.trimIndent(),
        )

        val visibleText = pane.document.getText(0, pane.document.length)
        assertFalse("Publication CSS was rendered as page text: $visibleText", visibleText.contains("text-align"))
        assertTrue(visibleText.contains("Readable paragraph"))
    }

    fun testDocumentationDisplaysEmbeddedDataImages() {
        val onePixelPng =
            "data:image/png;base64," +
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val pane = renderDocumentation(
            "<div class=\"focusaide-publication\"><img alt=\"diagram\" src=\"$onePixelPng\"></div>",
        )
        val imageElement = pane.document.defaultRootElement.descendants().single { it.name == "img" }
        val imageView = (pane.editorKit as HTMLEditorKit).viewFactory.create(imageElement)
        assertTrue("The documentation HTML did not create an image view", imageView is ImageView)

        val image = (imageView as ImageView).image
        assertNotNull("The embedded EPUB image could not be decoded", image)
        val loaded = ImageIcon(image)
        assertTrue("The embedded EPUB image has no readable width", loaded.iconWidth > 0)
        assertTrue("The embedded EPUB image has no readable height", loaded.iconHeight > 0)
    }

    fun testDocumentationRestoresChapterViewportWithoutReportingProgrammaticScroll() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 1_000)
        val reported = mutableListOf<Double>()
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.6,
            onViewportChanged = reported::add,
            schedule = { it() },
        )

        viewport.restore()

        assertEquals(540, scrollPane.verticalScrollBar.value)
        scrollPane.verticalScrollBar.maximum = 2_000
        assertEquals("Restored position did not survive delayed content layout", 1_140, scrollPane.verticalScrollBar.value)
        assertTrue(reported.isEmpty())
        assertNull("Restoring the saved position must not masquerade as user scrolling", viewport.close())
    }

    fun testDocumentationViewportScrollsWithDirectionKeys() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 1_000)
        val reported = mutableListOf<Double>()
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.0,
            onViewportChanged = reported::add,
            schedule = { it() },
        )
        viewport.restore()
        val down = KeyEvent(
            scrollPane,
            KeyEvent.KEY_PRESSED,
            0L,
            0,
            KeyEvent.VK_DOWN,
            KeyEvent.CHAR_UNDEFINED,
        )

        assertTrue("The Documentation popup did not handle the Down key", viewport.handleKeyPressed(down))
        assertTrue("The Down key did not scroll the Documentation popup", scrollPane.verticalScrollBar.value > 0)
        assertTrue("Keyboard scrolling did not report progress", reported.single() > 0.0)
        viewport.close()
    }

    fun testThemeRecomposeFlushesPendingUserViewportAndRetainsIt() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 1_000)
        val listenersBefore = scrollPane.mouseWheelListeners.toSet()
        val reported = mutableListOf<Double>()
        val scheduled = ArrayDeque<() -> Unit>()
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.1,
            onViewportChanged = reported::add,
            schedule = scheduled::addLast,
        )
        viewport.restore()
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()
        val viewportWheelListener = (scrollPane.mouseWheelListeners.toSet() - listenersBefore).single()

        viewportWheelListener.mouseWheelMoved(
            MouseWheelEvent(
                scrollPane,
                MouseEvent.MOUSE_WHEEL,
                0L,
                0,
                0,
                0,
                0,
                false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL,
                1,
                1,
            ),
        )
        scrollPane.verticalScrollBar.value = 450
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()
        assertEquals(0.5, reported.single(), 0.01)
        reported.clear()

        viewport.recompose {}

        assertEquals(0.5, reported.single(), 0.01)
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()
        assertEquals(0.5, requireNotNull(viewport.close()), 0.01)
    }

    fun testDocumentationImageRendererDoesNotOpenRemoteOrLocalResources() {
        listOf("https://example.com/tracker.png", "file:///etc/passwd").forEach { source ->
            val pane = renderDocumentation("<img alt=\"blocked\" src=\"$source\">")
            val imageElement = pane.document.defaultRootElement.descendants().single { it.name == "img" }
            val imageView = (pane.editorKit as HTMLEditorKit).viewFactory.create(imageElement) as ImageView

            assertNull("Unsafe image resource was accepted: $source", imageView.imageURL)
        }
    }

    fun testReaderDocumentCspAllowsOnlyInlineStylesAndEmbeddedImages() {
        val html = ReaderHtmlComposer.compose("<p>Safe body</p>", "body { color: inherit; }")

        assertTrue(html.contains("default-src 'none'"))
        assertTrue(html.contains("img-src data:"))
        assertTrue(html.contains("style-src 'unsafe-inline'"))
        assertTrue(html.contains("base-uri 'none'"))
    }

    private fun renderDocumentation(richHtml: String): JEditorPane {
        val locator = ReadingLocator(SpineItemId("chapter"), 0)
        val presentation = WindowPresentation(
            windowId = WindowId("documentation-test"),
            requestedSurface = ReadingSurface.DOCUMENTATION_POPUP,
            actualSurface = ReadingSurface.DOCUMENTATION_POPUP,
            slice = ReadingSlice(
                startInclusive = locator,
                endExclusive = locator,
                plainText = "Readable paragraph",
                richHtml = SanitizedHtml(richHtml),
                spineTitle = null,
                wholeBookProgress = 0.0,
            ),
        )
        return JEditorPane("text/html", "").also { pane ->
            ReadingPopups.applyDocumentationHtml(pane, presentation)
        }
    }
}

private fun javax.swing.text.Element.descendants(): Sequence<javax.swing.text.Element> = sequence {
    yield(this@descendants)
    repeat(elementCount) { index -> yieldAll(getElement(index).descendants()) }
}
