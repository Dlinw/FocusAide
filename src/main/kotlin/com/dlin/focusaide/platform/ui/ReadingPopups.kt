package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.platform.PageScrollResult
import com.dlin.focusaide.platform.SurfaceContext
import com.dlin.focusaide.platform.actions.CYCLE_SURFACE_ACTION_ID
import com.dlin.focusaide.platform.actions.NEXT_PAGE_ACTION_ID
import com.dlin.focusaide.platform.actions.PREVIOUS_PAGE_ACTION_ID
import com.dlin.focusaide.platform.actions.TOGGLE_READER_ACTION_ID
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.components.service
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ide.ui.LafManagerListener
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import java.util.EnumSet
import javax.swing.JEditorPane
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.ChangeListener
import javax.swing.event.HyperlinkEvent

internal object ReadingPopups {
    fun showDocumentation(
        context: SurfaceContext,
        presentation: WindowPresentation,
        onViewportChanged: (Double) -> Unit,
        onClosed: (Double?) -> Unit,
    ): JBPopup? {
        val editor = context.editor ?: return null
        val pane = htmlPane(context, presentation)
        val scrollPane = JBScrollPane(pane).apply {
            preferredSize = JBUI.size(560, 360)
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        scrollPane.viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) {
                pane.revalidate()
                pane.repaint()
            }
        })
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = presentation.slice.initialViewportFraction,
            onViewportChanged = onViewportChanged,
        )
        val keyHandler = ReadingPopupKeyHandler(
            invokeAction = { actionId, event -> invokeAction(context, actionId, event) },
        )
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scrollPane, pane)
            .setProject(context.project)
            .setResizable(true)
            .setMovable(true)
            .setDimensionServiceKey(context.project, DOCUMENTATION_DIMENSION_KEY, true)
            .setFocusable(false)
            .setRequestFocus(false)
            .setKeyEventHandler(keyHandler::handle)
            .setCancelKeyEnabled(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .createPopup()
        popup.installPageScroller(presentation, viewport)
        installYieldListeners(context, popup)
        ApplicationManager.getApplication().messageBus.connect(popup).subscribe(
            LafManagerListener.TOPIC,
            LafManagerListener {
                viewport.recompose { applyDocumentationHtml(pane, presentation) }
            },
        )
        popup.notifyWhenClosed { onClosed(viewport.close()) }
        popup.showInBestPositionFor(editor)
        viewport.restore()
        return popup
    }

    fun showCompletion(
        context: SurfaceContext,
        presentation: WindowPresentation,
        onClosed: () -> Unit,
    ): JBPopup? {
        val editor = context.editor ?: return null
        val list = completionList(presentation.slice.plainText)
        val scrollPane = JBScrollPane(list).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = Dimension(COMPLETION_POPUP_WIDTH, list.preferredScrollableViewportSize.height)
        }
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = presentation.slice.initialViewportFraction,
            onViewportChanged = {},
        )
        val keyHandler = ReadingPopupKeyHandler(
            invokeAction = { actionId, event -> invokeAction(context, actionId, event) },
        )
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scrollPane, list)
            .setFocusable(false)
            .setRequestFocus(false)
            .setKeyEventHandler(keyHandler::handle)
            .setCancelKeyEnabled(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .createPopup()
        popup.installPageScroller(presentation, viewport)
        installYieldListeners(context, popup)
        popup.notifyWhenClosed {
            viewport.close()
            onClosed()
        }
        popup.showInBestPositionFor(editor)
        viewport.restore()
        return popup
    }

    internal fun scrollPage(
        popup: JBPopup,
        presentation: WindowPresentation,
        direction: NavigationDirection,
    ): PageScrollResult? {
        val state = popup.content.getClientProperty(PAGE_SCROLLER_PROPERTY) as? PopupPageState ?: return null
        if (state.presentation !== presentation) return null
        return state.scroller.scrollPage(direction)
    }

    internal fun completionList(text: String): JBList<String> {
        val list = JBList<String>()
        val metrics = list.getFontMetrics(list.font)
        val candidates = completionCandidates(
            text = text,
            maximumWidth = COMPLETION_TEXT_WIDTH,
            textWidth = metrics::stringWidth,
        )
        return list.apply {
            setListData(candidates.toTypedArray())
            visibleRowCount = candidates.size.coerceIn(1, 8)
            selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
            selectedIndex = -1
            border = JBUI.Borders.empty(2)
            fixedCellHeight = JBUI.scale(24)
            fixedCellWidth = JBUI.scale(480)
            setExpandableItemsEnabled(false)
        }
    }

    internal fun completionCandidates(
        text: String,
        maximumWidth: Int,
        textWidth: (String) -> Int,
    ): List<String> {
        require(maximumWidth > 0)
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return listOf("")
        val rows = mutableListOf<String>()
        var lineStart = 0
        while (lineStart < normalized.length) {
            while (lineStart < normalized.length && normalized[lineStart].isWhitespace()) lineStart += 1
            if (lineStart >= normalized.length) break

            var index = lineStart
            var fittingEnd = lineStart
            var preferredBreak = lineStart
            while (index < normalized.length) {
                val codePoint = normalized.codePointAt(index)
                val next = index + Character.charCount(codePoint)
                val candidate = normalized.substring(lineStart, next).trimEnd()
                val fits = textWidth(candidate) <= maximumWidth
                if (!fits && fittingEnd > lineStart) break
                fittingEnd = next
                index = next
                if (isPreferredCompletionBreak(codePoint)) preferredBreak = next
                if (!fits) break
            }

            val rowEnd = preferredBreak.takeIf { it > lineStart && fittingEnd < normalized.length }
                ?: fittingEnd
            rows += normalized.substring(lineStart, rowEnd).trim()
            lineStart = rowEnd
        }
        return rows.ifEmpty { listOf("") }
    }

    private fun htmlPane(context: SurfaceContext, presentation: WindowPresentation): JEditorPane {
        return DocumentationHtmlPane().apply {
            isEditable = false
            isOpaque = true
            this.background = UIUtil.getPanelBackground()
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            addHyperlinkListener { event ->
                if (event.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                    val rawUrl = event.url?.toExternalForm() ?: event.description
                    val spineTarget = ExternalLinkSupport.spineTarget(rawUrl)
                    if (spineTarget != null) {
                        service<SurfaceCoordinator>().jumpToAsync(
                            context.project,
                            spineTarget.spineItemId,
                            fragment = spineTarget.fragment,
                        )
                    } else {
                        ExternalLinkSupport.confirmAndBrowse(context.project, rawUrl)
                    }
                }
            }
            applyDocumentationHtml(this, presentation)
        }
    }

    internal fun applyDocumentationHtml(pane: JEditorPane, presentation: WindowPresentation) {
        val html = presentation.slice.richHtml?.value
            ?: "<p>${escapeHtml(presentation.slice.plainText)}</p>"
        val cssBackground = UIUtil.getPanelBackground().toCssHex()
        val cssForeground = UIUtil.getLabelForeground().toCssHex()
        pane.background = UIUtil.getPanelBackground()
        pane.installSanitizedDataImageEditorKit()
        pane.text = ReaderHtmlComposer.compose(
            contentHtml = html,
            themeCss = """
            body { background: $cssBackground; color: $cssForeground; font-family: sans-serif; padding: 8px; }
            a { color: $cssForeground; } pre, code { font-family: monospace; }
            img { max-width: 100%; height: auto; }
            p, li, pre, code { overflow-wrap: anywhere; word-wrap: break-word; }
            """.trimIndent(),
        )
    }

    private fun JBPopup.notifyWhenClosed(callback: () -> Unit) {
        addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) = callback()
        })
    }

    private fun installYieldListeners(
        context: SurfaceContext,
        popup: JBPopup,
    ) {
        context.editor?.let { editor ->
            editor.document.addDocumentListener(
                object : DocumentListener {
                    override fun documentChanged(event: DocumentEvent) {
                        if (!popup.isDisposed) popup.cancel()
                    }
                },
                popup,
            )
            val keyListener = object : KeyAdapter() {
                override fun keyTyped(event: KeyEvent) {
                    if (!event.keyChar.isISOControl()) dismissAfterCurrentInput(popup)
                }

                override fun keyPressed(event: KeyEvent) {
                    if (event.keyCode == KeyEvent.VK_ENTER) dismissAfterCurrentInput(popup)
                }
            }
            editor.contentComponent.addKeyListener(keyListener)
            Disposer.register(popup) {
                editor.contentComponent.removeKeyListener(keyListener)
            }
        }
        context.project.messageBus.connect(popup).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (!popup.isDisposed) popup.cancel()
                }
            },
        )
    }

    private fun dismissAfterCurrentInput(popup: JBPopup) {
        ApplicationManager.getApplication().invokeLater {
            if (!popup.isDisposed) popup.cancel()
        }
    }

    private fun java.awt.Color.toCssHex(): String =
        "#%02x%02x%02x".format(red, green, blue)

    private fun escapeHtml(value: String): String = buildString(value.length) {
        value.forEach { character ->
            append(
                when (character) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '"' -> "&quot;"
                    else -> character
                },
            )
        }
    }

    private fun isPreferredCompletionBreak(codePoint: Int): Boolean {
        if (Character.isWhitespace(codePoint)) return true
        if (Character.UnicodeScript.of(codePoint) in COMPLETION_BREAK_SCRIPTS) return true
        return Character.getType(codePoint) in COMPLETION_PUNCTUATION_TYPES
    }

    private val COMPLETION_BREAK_SCRIPTS = EnumSet.of(
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
    )
    private val COMPLETION_PUNCTUATION_TYPES = setOf(
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
    )
    private val COMPLETION_POPUP_WIDTH = JBUI.scale(500)
    private val COMPLETION_TEXT_WIDTH = JBUI.scale(440)
    private const val DOCUMENTATION_DIMENSION_KEY = "FocusAide.DocumentationPopup"

    private fun invokeAction(context: SurfaceContext, actionId: String, event: KeyEvent): Boolean {
        val actionManager = ActionManager.getInstance()
        val action = actionManager.getAction(actionId) ?: return false
        actionManager.tryToExecute(
            action,
            event,
            context.editor?.contentComponent,
            "FocusAide.ReadingPopup",
            true,
        )
        return true
    }

    private fun JBPopup.installPageScroller(
        presentation: WindowPresentation,
        scroller: PopupPageScroller,
    ) {
        content.putClientProperty(PAGE_SCROLLER_PROPERTY, PopupPageState(presentation, scroller))
    }

    private data class PopupPageState(
        val presentation: WindowPresentation,
        val scroller: PopupPageScroller,
    )

    private const val PAGE_SCROLLER_PROPERTY = "FocusAide.PopupPageScroller"
}

private class DocumentationHtmlPane : JEditorPane("text/html", "") {
    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false

    override fun getMinimumSize(): Dimension = super.getMinimumSize().apply { width = 0 }
}

internal class ReadingPopupKeyHandler(
    private val isEventForAction: (KeyEvent, String) -> Boolean = KeymapUtil::isEventForAction,
    private val invokeAction: (String, KeyEvent) -> Boolean,
) {
    fun handle(event: KeyEvent): Boolean {
        if (event.id != KeyEvent.KEY_PRESSED || event.isConsumed) return false
        val actionId = READER_ACTION_IDS.firstOrNull { isEventForAction(event, it) } ?: return false
        return invokeAction(actionId, event)
    }

    private companion object {
        val READER_ACTION_IDS = listOf(
            TOGGLE_READER_ACTION_ID,
            CYCLE_SURFACE_ACTION_ID,
            PREVIOUS_PAGE_ACTION_ID,
            NEXT_PAGE_ACTION_ID,
        )
    }
}

internal fun interface PopupPageScroller {
    fun scrollPage(direction: NavigationDirection): PageScrollResult
}

internal class DocumentationViewport(
    private val scrollPane: JBScrollPane,
    initialFraction: Double,
    private val onViewportChanged: (Double) -> Unit,
    private val schedule: (() -> Unit) -> Unit = { task -> SwingUtilities.invokeLater { task() } },
    nowNanos: () -> Long = System::nanoTime,
    layoutSettleNanos: Long = POPUP_LAYOUT_SETTLE_NANOS,
    layoutGeometryReady: (() -> Boolean)? = null,
) : PopupPageScroller {
    private val scrollBar = scrollPane.verticalScrollBar
    private val layoutReadiness = ScrollLayoutReadiness(
        scrollPane = scrollPane,
        schedule = schedule,
        nowNanos = nowNanos,
        settleNanos = layoutSettleNanos,
        geometryReady = layoutGeometryReady,
    )
    private var fraction = initialFraction.coerceViewportFraction()
    private var userScrolled = false
    private var closed = false
    private var restoring = true
    private var restoreRevision = 0L
    private var restorePassScheduled = false
    private var publishScheduled = false
    private val wheelListener = MouseWheelListener(::wheelMoved)
    private val scrollBarMouseListener = object : MouseAdapter() {
        override fun mousePressed(event: MouseEvent) {
            beginUserScroll()
        }

        override fun mouseReleased(event: MouseEvent) {
            if (!closed) publishCurrentFraction()
        }
    }
    private val scrollModelListener = ChangeListener {
        if (restoring && !closed) requestRestorePass(restoreRevision)
    }

    init {
        scrollPane.addMouseWheelListener(wheelListener)
        scrollBar.addMouseListener(scrollBarMouseListener)
        scrollBar.model.addChangeListener(scrollModelListener)
    }

    fun restore() {
        restore(fraction)
    }

    override fun scrollPage(direction: NavigationDirection): PageScrollResult {
        if (closed) return PageScrollResult.NOT_READY
        val sign = if (direction == NavigationDirection.PREVIOUS) -1 else 1
        val unit = scrollBar.getUnitIncrement(sign).coerceAtLeast(JBUI.scale(16))
        val distance = (scrollBar.visibleAmount - unit).coerceAtLeast(unit)
        val maximumValue = (scrollBar.maximum - scrollBar.visibleAmount).coerceAtLeast(scrollBar.minimum)
        if (maximumValue <= scrollBar.minimum && !layoutReadiness.isReady) return PageScrollResult.NOT_READY
        val target = (scrollBar.value + sign * distance).coerceIn(scrollBar.minimum, maximumValue)
        if (target == scrollBar.value) {
            return if (layoutReadiness.isReady) PageScrollResult.BOUNDARY else PageScrollResult.NOT_READY
        }
        beginUserScroll()
        scrollBar.value = target
        publishCurrentFraction()
        return PageScrollResult.SCROLLED
    }

    fun recompose(updateHtml: () -> Unit) {
        if (closed) return
        val retained = currentFraction()
        if (userScrolled) onViewportChanged(retained)
        updateHtml()
        restore(retained)
    }

    fun close(): Double? {
        if (closed) return null
        closed = true
        restoreRevision += 1
        scrollPane.removeMouseWheelListener(wheelListener)
        scrollBar.removeMouseListener(scrollBarMouseListener)
        scrollBar.model.removeChangeListener(scrollModelListener)
        layoutReadiness.close()
        return currentFraction().takeIf { userScrolled }
    }

    private fun wheelMoved(event: MouseWheelEvent) {
        if (closed || event.wheelRotation == 0) return
        beginUserScroll()
        if (publishScheduled) return
        publishScheduled = true
        schedule {
            publishScheduled = false
            if (!closed) publishCurrentFraction()
        }
    }

    private fun beginUserScroll() {
        userScrolled = true
        restoring = false
        restoreRevision += 1
    }

    private fun publishCurrentFraction() {
        fraction = scrollBar.viewportFraction(fraction)
        onViewportChanged(fraction)
    }

    private fun currentFraction(): Double =
        if (restoring) fraction else scrollBar.viewportFraction(fraction)

    private fun restore(target: Double) {
        if (closed) return
        fraction = target.coerceViewportFraction()
        restoring = true
        layoutReadiness.reset()
        val revision = ++restoreRevision
        requestRestorePass(revision)
    }

    private fun requestRestorePass(revision: Long) {
        if (restorePassScheduled) return
        restorePassScheduled = true
        schedule restore@{
            restorePassScheduled = false
            if (closed || !restoring) return@restore
            if (revision != restoreRevision) {
                requestRestorePass(restoreRevision)
                return@restore
            }
            scrollBar.setViewportFraction(fraction)
        }
    }

}

private class ScrollLayoutReadiness(
    private val scrollPane: JBScrollPane,
    private val schedule: (() -> Unit) -> Unit,
    private val nowNanos: () -> Long,
    private val settleNanos: Long,
    private val geometryReady: (() -> Boolean)?,
) {
    init {
        require(settleNanos >= 0)
    }

    private val scrollBar = scrollPane.verticalScrollBar
    private var closed = false
    private var revision = 0L
    private var passScheduled = false
    private var observedSignature: LayoutSignature? = null
    private var settledAtNanos: Long? = null
    private val layoutListener = ChangeListener {
        if (!closed && signature() != observedSignature) reset()
    }

    init {
        scrollBar.model.addChangeListener(layoutListener)
        scrollPane.viewport.addChangeListener(layoutListener)
    }

    val isReady: Boolean
        get() = settledAtNanos?.let { settledAt -> nowNanos() - settledAt >= settleNanos } == true

    fun reset() {
        if (closed) return
        settledAtNanos = null
        observedSignature = null
        val currentRevision = ++revision
        requestPass(currentRevision)
    }

    fun close() {
        if (closed) return
        closed = true
        revision += 1
        scrollBar.model.removeChangeListener(layoutListener)
        scrollPane.viewport.removeChangeListener(layoutListener)
    }

    private fun requestPass(requestedRevision: Long) {
        if (passScheduled || closed) return
        passScheduled = true
        schedule settle@{
            passScheduled = false
            if (closed) return@settle
            if (requestedRevision != revision) {
                requestPass(revision)
                return@settle
            }
            val current = signature()
            if (current == observedSignature) {
                settledAtNanos = if (geometryReady?.invoke() ?: current.isLaidOut) nowNanos() else null
            } else {
                observedSignature = current
                requestPass(requestedRevision)
            }
        }
    }

    private fun signature(): LayoutSignature = LayoutSignature(
        minimum = scrollBar.minimum,
        maximum = scrollBar.maximum,
        visibleAmount = scrollBar.visibleAmount,
        viewportWidth = scrollPane.viewport.extentSize.width,
        viewportHeight = scrollPane.viewport.extentSize.height,
        viewWidth = scrollPane.viewport.view?.preferredSize?.width ?: 0,
        viewHeight = scrollPane.viewport.view?.preferredSize?.height ?: 0,
    )

    private data class LayoutSignature(
        val minimum: Int,
        val maximum: Int,
        val visibleAmount: Int,
        val viewportWidth: Int,
        val viewportHeight: Int,
        val viewWidth: Int,
        val viewHeight: Int,
    ) {
        val isLaidOut: Boolean
            get() = viewportWidth > 0 && viewportHeight > 0 && viewWidth > 0 && viewHeight > 0
    }
}

private const val POPUP_LAYOUT_SETTLE_NANOS = 100_000_000L

private fun javax.swing.JScrollBar.viewportFraction(fallback: Double): Double {
    val scrollable = maximum - minimum - visibleAmount
    if (scrollable <= 0) return fallback.coerceViewportFraction()
    return ((value - minimum).toDouble() / scrollable).coerceViewportFraction()
}

private fun javax.swing.JScrollBar.setViewportFraction(fraction: Double) {
    val scrollable = (maximum - minimum - visibleAmount).coerceAtLeast(0)
    value = minimum + (scrollable * fraction.coerceViewportFraction()).toInt()
}

private fun Double.coerceViewportFraction(): Double =
    takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 0.0
