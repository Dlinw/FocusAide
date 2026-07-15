package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.platform.SurfaceContext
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
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import javax.swing.JEditorPane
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
            minimumSize = JBUI.size(320, 180)
        }
        val viewport = DocumentationViewport(
            scrollPane = scrollPane,
            initialFraction = presentation.slice.initialViewportFraction,
            onViewportChanged = onViewportChanged,
        )
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scrollPane, pane)
            .setFocusable(false)
            .setRequestFocus(false)
            .setCancelKeyEnabled(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .createPopup()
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
        val candidates = completionCandidates(presentation.slice.plainText)
        val list = JBList(candidates).apply {
            visibleRowCount = candidates.size.coerceIn(1, 8)
            selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
            selectedIndex = -1
            border = JBUI.Borders.empty(2)
            fixedCellHeight = JBUI.scale(24)
            preferredSize = Dimension(JBUI.scale(500), preferredScrollableViewportSize.height)
        }
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(JBScrollPane(list), list)
            .setFocusable(false)
            .setRequestFocus(false)
            .setCancelKeyEnabled(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .createPopup()
        installYieldListeners(context, popup)
        popup.notifyWhenClosed(onClosed)
        popup.showInBestPositionFor(editor)
        return popup
    }

    internal fun completionCandidates(text: String): List<String> {
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return listOf("")
        val words = normalized.split(' ')
        val rows = mutableListOf<String>()
        var current = StringBuilder()
        words.forEach { word ->
            if (current.isNotEmpty() && current.length + word.length + 1 > 78) {
                rows += current.toString()
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(word)
        }
        if (current.isNotEmpty()) rows += current.toString()
        return rows.take(8)
    }

    private fun htmlPane(context: SurfaceContext, presentation: WindowPresentation): JEditorPane {
        return JEditorPane("text/html", "").apply {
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
            """.trimIndent(),
        )
    }

    private fun JBPopup.notifyWhenClosed(callback: () -> Unit) {
        addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) = callback()
        })
    }

    private fun installYieldListeners(context: SurfaceContext, popup: JBPopup) {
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
}

internal class DocumentationViewport(
    private val scrollPane: JBScrollPane,
    initialFraction: Double,
    private val onViewportChanged: (Double) -> Unit,
    private val schedule: (() -> Unit) -> Unit = { task -> SwingUtilities.invokeLater { task() } },
) {
    private val scrollBar = scrollPane.verticalScrollBar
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
