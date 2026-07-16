package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowId
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.platform.SurfaceContext
import com.dlin.focusaide.platform.PageScrollResult
import com.dlin.focusaide.platform.actions.NEXT_PAGE_ACTION_ID
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Container
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.ArrayDeque
import javax.imageio.ImageIO
import javax.swing.DefaultBoundedRangeModel
import javax.swing.ImageIcon
import javax.swing.JEditorPane
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.ImageView

class ReadingPopupsTest : BasePlatformTestCase() {
    fun testDocumentationPopupRoutesPageShortcutsAndTracksTheViewportWidth() {
        myFixture.configureByText("Reader.java", "class Reader {}")
        val reported = mutableListOf<Double>()
        val presentation = documentationPresentation(
            (1..100).joinToString("") { "<p>Readable paragraph $it</p>" },
        )
        val popup = requireNotNull(
            ReadingPopups.showDocumentation(
                context = SurfaceContext(project, myFixture.editor),
                presentation = presentation,
                onViewportChanged = reported::add,
                onClosed = {},
            ),
        )

        try {
            val scrollPane = requireNotNull(popup.content.descendants().filterIsInstance<JBScrollPane>().firstOrNull())
            val pane = requireNotNull(popup.content.descendants().filterIsInstance<JEditorPane>().firstOrNull())
            scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 1_000)
            val pageDown = KeyEvent(
                myFixture.editor.contentComponent,
                KeyEvent.KEY_PRESSED,
                0L,
                InputEvent.CTRL_DOWN_MASK,
                KeyEvent.VK_PAGE_DOWN,
                KeyEvent.CHAR_UNDEFINED,
            )
            val barePageDown = KeyEvent(
                myFixture.editor.contentComponent,
                KeyEvent.KEY_PRESSED,
                0L,
                0,
                KeyEvent.VK_PAGE_DOWN,
                KeyEvent.CHAR_UNDEFINED,
            )

            assertTrue(
                "The popup did not route its configured next-page shortcut",
                popup.dispatchKeyEvent(pageDown),
            )
            assertEquals(
                "Global page actions cannot reach the Documentation popup scroller",
                PageScrollResult.SCROLLED,
                ReadingPopups.scrollPage(popup, presentation, NavigationDirection.NEXT),
            )
            assertTrue("Ctrl+PageDown did not move the Documentation viewport", scrollPane.verticalScrollBar.value > 0)
            assertFalse("Documentation must not intercept bare PageDown", popup.dispatchKeyEvent(barePageDown))
            assertTrue("Documentation HTML does not reflow to the resized viewport", pane.scrollableTracksViewportWidth)
            assertEquals(
                "Resizable Documentation must not retain a horizontal text viewport",
                javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
                scrollPane.horizontalScrollBarPolicy,
            )
            assertTrue(
                "Documentation still imposes a 320px content minimum",
                scrollPane.minimumSize.width < JBUI.scale(320),
            )
        } finally {
            popup.cancel()
        }
    }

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

    fun testCompletionPageShortcutScrollsItsVisibleRowsBeforeGlobalNavigation() {
        myFixture.configureByText("Reader.java", "class Reader {}")
        val text = (1..80).joinToString(" ") { index ->
            "Completion row $index contains enough readable text to require another visible line."
        }
        val basePresentation = documentationPresentation("<p>unused</p>")
        val presentation = basePresentation.copy(
            requestedSurface = ReadingSurface.COMPLETION_POPUP,
            actualSurface = ReadingSurface.COMPLETION_POPUP,
            slice = basePresentation.slice.copy(
                plainText = text,
                richHtml = null,
            ),
        )
        val popup = requireNotNull(
            ReadingPopups.showCompletion(
                context = SurfaceContext(project, myFixture.editor),
                presentation = presentation,
                onClosed = {},
            ),
        )

        try {
            val scrollPane = requireNotNull(popup.content.descendants().filterIsInstance<JBScrollPane>().firstOrNull())
            scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 192, 0, 1_920)
            val pageDown = KeyEvent(
                myFixture.editor.contentComponent,
                KeyEvent.KEY_PRESSED,
                0L,
                InputEvent.CTRL_DOWN_MASK,
                KeyEvent.VK_PAGE_DOWN,
                KeyEvent.CHAR_UNDEFINED,
            )

            assertTrue("The Completion popup did not route Ctrl+PageDown", popup.dispatchKeyEvent(pageDown))
            val newerPresentation = presentation.copy(
                slice = presentation.slice.copy(plainText = "new model slice"),
            )
            assertNull(
                "A stale Completion popup accepted navigation for a newer presentation",
                ReadingPopups.scrollPage(popup, newerPresentation, NavigationDirection.NEXT),
            )
            assertEquals(0, scrollPane.verticalScrollBar.value)
            assertEquals(
                "Global page actions cannot reach the Completion popup scroller",
                PageScrollResult.SCROLLED,
                ReadingPopups.scrollPage(popup, presentation, NavigationDirection.NEXT),
            )
            assertTrue(
                "Ctrl+PageDown skipped the remaining Completion rows and entered global navigation",
                scrollPane.verticalScrollBar.value > 0,
            )
        } finally {
            popup.cancel()
        }
    }

    fun testPopupKeyHandlerForwardsAPageShortcutExactlyOnce() {
        val invokedActions = mutableListOf<String>()
        val handler = ReadingPopupKeyHandler(
            isEventForAction = { _, actionId -> actionId == NEXT_PAGE_ACTION_ID },
            invokeAction = { actionId, _ -> invokedActions += actionId; true },
        )
        val pageDown = KeyEvent(
            javax.swing.JPanel(),
            KeyEvent.KEY_PRESSED,
            0L,
            InputEvent.CTRL_DOWN_MASK,
            KeyEvent.VK_PAGE_DOWN,
            KeyEvent.CHAR_UNDEFINED,
        )

        assertTrue(handler.handle(pageDown))
        assertEquals(listOf(NEXT_PAGE_ACTION_ID), invokedActions)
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

    fun testDocumentationImageShrinksWithItsAllocatedViewportWithoutCreatingAMinimumWidth() {
        val pane = renderDocumentation(
            "<div class=\"focusaide-publication\"><img alt=\"wide diagram\" src=\"${pngDataUri(1_200, 600)}\"></div>",
        )
        val imageElement = pane.document.defaultRootElement.descendants().single { it.name == "img" }
        val imageView = (pane.editorKit as HTMLEditorKit).viewFactory.create(imageElement) as ImageView
        ImageIcon(imageView.image).iconWidth

        imageView.setSize(300f, 1_000f)
        val wideWidth = imageView.getPreferredSpan(javax.swing.text.View.X_AXIS)
        val wideHeight = imageView.getPreferredSpan(javax.swing.text.View.Y_AXIS)
        imageView.setSize(150f, 1_000f)
        val narrowWidth = imageView.getPreferredSpan(javax.swing.text.View.X_AXIS)
        val narrowHeight = imageView.getPreferredSpan(javax.swing.text.View.Y_AXIS)

        assertTrue("The embedded image ignored the 300px viewport: $wideWidth", wideWidth <= 300f)
        assertTrue("The embedded image ignored the resized 150px viewport: $narrowWidth", narrowWidth <= 150f)
        assertTrue("The embedded image did not dynamically shrink", narrowWidth < wideWidth)
        assertTrue("The embedded image did not preserve its aspect ratio while shrinking", narrowHeight < wideHeight)
        assertEquals(
            "An embedded image still imposes a horizontal minimum width",
            0f,
            imageView.getMinimumSpan(javax.swing.text.View.X_AXIS),
        )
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

    fun testDocumentationViewportScrollsByOneVisiblePage() {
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
        assertEquals(
            "The Documentation viewport could not scroll to its next page",
            PageScrollResult.SCROLLED,
            viewport.scrollPage(NavigationDirection.NEXT),
        )
        assertEquals(84, scrollPane.verticalScrollBar.value)
        assertTrue("Keyboard scrolling did not report progress", reported.single() > 0.0)
        viewport.close()
    }

    fun testDocumentationPageScrollDoesNotReachTheBoundaryWhileLayoutIsPending() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 100)
        val scheduled = ArrayDeque<() -> Unit>()
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.0,
            onViewportChanged = {},
            schedule = scheduled::addLast,
        )

        viewport.restore()
        assertEquals(
            "A pending layout was mistaken for the end of the chapter",
            PageScrollResult.NOT_READY,
            viewport.scrollPage(NavigationDirection.NEXT),
        )

        scrollPane.verticalScrollBar.maximum = 1_000
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()
        assertEquals(PageScrollResult.SCROLLED, viewport.scrollPage(NavigationDirection.NEXT))
        assertTrue("Ctrl+PageDown did not scroll after layout completed", scrollPane.verticalScrollBar.value > 0)
        viewport.close()
    }

    fun testDocumentationZeroRangeRestorePassDoesNotMasqueradeAsChapterBoundary() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 100)
        val scheduled = ArrayDeque<() -> Unit>()
        var nowNanos = 0L
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.0,
            onViewportChanged = {},
            schedule = scheduled::addLast,
            nowNanos = { nowNanos },
            layoutSettleNanos = 100L,
            layoutGeometryReady = { true },
        )

        viewport.restore()
        scheduled.removeFirst().invoke()

        assertEquals(
            "A zero-range restore pass was mistaken for the real end of the Documentation chapter",
            PageScrollResult.NOT_READY,
            viewport.scrollPage(NavigationDirection.NEXT),
        )

        scrollPane.verticalScrollBar.maximum = 1_000
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()
        assertEquals(PageScrollResult.SCROLLED, viewport.scrollPage(NavigationDirection.NEXT))
        assertTrue("Documentation did not become scrollable after its delayed layout", scrollPane.verticalScrollBar.value > 0)

        scrollPane.verticalScrollBar.value = 900
        nowNanos = 100L
        assertEquals(PageScrollResult.BOUNDARY, viewport.scrollPage(NavigationDirection.NEXT))
        viewport.close()
    }

    fun testStableZeroRangePopupNavigatesAfterLayoutSettles() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(0, 100, 0, 100)
        val scheduled = ArrayDeque<() -> Unit>()
        var nowNanos = 0L
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 0.0,
            onViewportChanged = {},
            schedule = scheduled::addLast,
            nowNanos = { nowNanos },
            layoutSettleNanos = 100L,
            layoutGeometryReady = { true },
        )

        viewport.restore()
        while (scheduled.isNotEmpty()) scheduled.removeFirst().invoke()

        assertEquals(PageScrollResult.NOT_READY, viewport.scrollPage(NavigationDirection.NEXT))
        nowNanos = 100L
        assertEquals(
            "A genuinely short popup never exposed its chapter boundary after layout settled",
            PageScrollResult.BOUNDARY,
            viewport.scrollPage(NavigationDirection.NEXT),
        )
        viewport.close()
    }

    fun testPopupPageUpScrollsBeforeInvokingPreviousNavigationAtTheTopEdge() {
        val scrollPane = JBScrollPane()
        scrollPane.verticalScrollBar.model = DefaultBoundedRangeModel(900, 100, 0, 1_000)
        var nowNanos = 0L
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = 1.0,
            onViewportChanged = {},
            schedule = { it() },
            nowNanos = { nowNanos },
            layoutSettleNanos = 100L,
            layoutGeometryReady = { true },
        )

        viewport.restore()
        assertEquals(PageScrollResult.SCROLLED, viewport.scrollPage(NavigationDirection.PREVIOUS))
        assertTrue("Ctrl+PageUp did not scroll upward within the visible popup", scrollPane.verticalScrollBar.value < 900)

        scrollPane.verticalScrollBar.value = 0
        nowNanos = 100L
        assertEquals(PageScrollResult.BOUNDARY, viewport.scrollPage(NavigationDirection.PREVIOUS))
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
        val presentation = documentationPresentation(richHtml)
        return JEditorPane("text/html", "").also { pane ->
            ReadingPopups.applyDocumentationHtml(pane, presentation)
        }
    }

    private fun documentationPresentation(richHtml: String): WindowPresentation {
        val locator = ReadingLocator(SpineItemId("chapter"), 0)
        return WindowPresentation(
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
    }

    private fun pngDataUri(width: Int, height: Int): String {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val bytes = ByteArrayOutputStream().use { output ->
            ImageIO.write(image, "png", output)
            output.toByteArray()
        }
        return "data:image/png;base64,${Base64.getEncoder().encodeToString(bytes)}"
    }
}

private fun Component.descendants(): Sequence<Component> = sequence {
    yield(this@descendants)
    if (this@descendants is Container) {
        components.forEach { child -> yieldAll(child.descendants()) }
    }
}

private fun javax.swing.text.Element.descendants(): Sequence<javax.swing.text.Element> = sequence {
    yield(this@descendants)
    repeat(elementCount) { index -> yieldAll(getElement(index).descendants()) }
}
