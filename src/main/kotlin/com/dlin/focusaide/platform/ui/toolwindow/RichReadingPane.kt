package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.domain.ReadingSlice
import com.intellij.openapi.Disposable
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.editor.colors.EditorColorsManager
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.BorderLayout
import javax.swing.event.HyperlinkEvent
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel

internal interface RichReadingPane : Disposable {
    val component: JComponent
    fun render(slice: ReadingSlice, style: RichReadingStyle = RichReadingStyle.ideDefault())
    fun clear()
    fun setViewportListener(listener: (Double) -> Unit)
}

internal data class RichReadingStyle(
    val fontFamily: String,
    val fontSize: Int,
    val lineSpacing: Double,
) {
    init {
        require(fontSize in 8..36)
        require(lineSpacing in 1.0..2.5)
    }

    companion object {
        fun ideDefault(): RichReadingStyle {
            val scheme = EditorColorsManager.getInstance().globalScheme
            return RichReadingStyle(scheme.editorFontName, scheme.editorFontSize, 1.5)
        }
    }
}

internal object RichReadingPaneFactory {
    fun create(
        jcefSupported: Boolean = JBCefApp.isSupported(),
        onExternalLink: (String) -> Unit = {},
        onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit = {},
    ): RichReadingPane =
        if (jcefSupported) {
            runCatching { JcefReadingPane(onExternalLink, onInternalLink) }
                .getOrElse { SwingReadingPane(onExternalLink, onInternalLink) }
        } else {
            SwingReadingPane(onExternalLink, onInternalLink)
        }
}

internal class JcefReadingPane(
    private val onExternalLink: (String) -> Unit,
    private val onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit,
) : RichReadingPane {
    private val browser = JBCefBrowser.createBuilder()
        .setEnableOpenDevToolsMenuItem(false)
        .build()
        .apply {
            setProperty(JBCefBrowserBase.Properties.NO_CONTEXT_MENU, true)
            setProperty(JBCefBrowserBase.Properties.NO_DEFAULT_AUTH_CREDENTIALS, true)
        }
    private val viewportQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private var viewportListener: (Double) -> Unit = {}
    @Volatile
    private var initialViewportFraction = 0.0
    private val loadHandler = object : CefLoadHandlerAdapter() {
        override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
            if (!frame.isMain) return
            val callback = viewportQuery.inject("String(ratio)")
            val initialFraction = initialViewportFraction.coerceIn(0.0, 1.0)
            cefBrowser.executeJavaScript(
                """
                (() => {
                  if (window.__focusAideViewportListener) return;
                  window.__focusAideViewportListener = true;
                  let timer;
                  const report = () => {
                    const max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
                    const ratio = Math.max(0, Math.min(1, window.scrollY / max));
                    $callback;
                  };
                  window.addEventListener('scroll', () => {
                    clearTimeout(timer);
                    timer = setTimeout(report, 120);
                  }, { passive: true });
                  requestAnimationFrame(() => {
                    const max = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
                    window.scrollTo(0, max * $initialFraction);
                    report();
                  });
                })();
                """.trimIndent(),
                frame.url,
                0,
            )
        }
    }
    private val requestHandler = object : CefRequestHandlerAdapter() {
        override fun onBeforeBrowse(
            cefBrowser: CefBrowser,
            frame: CefFrame,
            request: CefRequest,
            userGesture: Boolean,
            isRedirect: Boolean,
        ): Boolean = blockOrConfirm(request.url)

        override fun onOpenURLFromTab(
            cefBrowser: CefBrowser,
            frame: CefFrame,
            targetUrl: String,
            userGesture: Boolean,
        ): Boolean = blockOrConfirm(targetUrl)
    }

    init {
        viewportQuery.addHandler { raw ->
            raw.toDoubleOrNull()?.let { ratio ->
                UIUtil.invokeLaterIfNeeded { viewportListener(ratio.coerceIn(0.0, 1.0)) }
            }
            null
        }
        browser.jbCefClient.addLoadHandler(loadHandler, browser.cefBrowser)
        browser.jbCefClient.addRequestHandler(requestHandler, browser.cefBrowser)
    }

    override val component: JComponent = browser.component

    override fun render(slice: ReadingSlice, style: RichReadingStyle) {
        initialViewportFraction = slice.initialViewportFraction
        browser.loadHTML(themedHtml(slice, style))
    }

    override fun clear() {
        initialViewportFraction = 0.0
        browser.loadHTML(themedHtml(null, RichReadingStyle.ideDefault()))
    }

    override fun setViewportListener(listener: (Double) -> Unit) {
        viewportListener = listener
    }

    override fun dispose() {
        browser.jbCefClient.removeLoadHandler(loadHandler, browser.cefBrowser)
        browser.jbCefClient.removeRequestHandler(requestHandler, browser.cefBrowser)
        viewportQuery.dispose()
        browser.dispose()
    }

    private fun blockOrConfirm(rawUrl: String): Boolean {
        val spineTarget = com.dlin.focusaide.platform.ui.ExternalLinkSupport.spineTarget(rawUrl)
        if (spineTarget != null) {
            UIUtil.invokeLaterIfNeeded { onInternalLink(spineTarget) }
            return true
        }
        val target = com.dlin.focusaide.platform.ui.ExternalLinkSupport.confirmedTarget(rawUrl)
        if (target != null) {
            UIUtil.invokeLaterIfNeeded { onExternalLink(target) }
            return true
        }
        return !rawUrl.startsWith("data:", ignoreCase = true) &&
            !rawUrl.equals("about:blank", ignoreCase = true)
    }
}

internal class SwingReadingPane(
    private val onExternalLink: (String) -> Unit = {},
    private val onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit = {},
) : RichReadingPane {
    private val editor = JEditorPane("text/html", "").apply {
        isEditable = false
        isOpaque = true
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        addHyperlinkListener { event ->
            if (event.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                val rawUrl = event.url?.toExternalForm() ?: event.description
                val spineTarget = com.dlin.focusaide.platform.ui.ExternalLinkSupport.spineTarget(rawUrl)
                if (spineTarget != null) {
                    onInternalLink(spineTarget)
                } else {
                    com.dlin.focusaide.platform.ui.ExternalLinkSupport.confirmedTarget(rawUrl)
                        ?.let(onExternalLink)
                }
            }
        }
    }
    private val scrollPane = JBScrollPane(editor)
    private var viewportListener: (Double) -> Unit = {}
    override val component: JComponent = JPanel(BorderLayout()).apply {
        add(scrollPane, BorderLayout.CENTER)
    }

    init {
        scrollPane.verticalScrollBar.addAdjustmentListener { event ->
            val bar = event.adjustable
            val scrollable = (bar.maximum - bar.visibleAmount).coerceAtLeast(1)
            viewportListener((bar.value.toDouble() / scrollable).coerceIn(0.0, 1.0))
        }
    }

    override fun render(slice: ReadingSlice, style: RichReadingStyle) {
        editor.text = themedHtml(slice, style)
        editor.caretPosition = 0
        UIUtil.invokeLaterIfNeeded {
            val bar = scrollPane.verticalScrollBar
            val maximum = (bar.maximum - bar.visibleAmount).coerceAtLeast(0)
            bar.value = (maximum * slice.initialViewportFraction.coerceIn(0.0, 1.0)).toInt()
        }
    }

    override fun clear() {
        editor.text = themedHtml(null, RichReadingStyle.ideDefault())
    }

    override fun setViewportListener(listener: (Double) -> Unit) {
        viewportListener = listener
    }

    internal fun displayedText(): String = editor.text

    override fun dispose() {
        clear()
    }
}

private fun themedHtml(slice: ReadingSlice?, style: RichReadingStyle): String {
    val background = UIUtil.getPanelBackground().toCssHex()
    val foreground = UIUtil.getLabelForeground().toCssHex()
    val body = slice?.richHtml?.value ?: slice?.plainText?.let(::escapeHtml).orEmpty()
    return """
        <html><head><style>
        html, body { background: $background; color: $foreground; }
        body { font-family: '${style.fontFamily.escapeCssString()}'; font-size: ${style.fontSize}px; line-height: ${style.lineSpacing}; padding: 16px 20px; }
        h1, h2, h3, h4, h5, h6 { color: $foreground; }
        a { color: $foreground; text-decoration: underline; }
        pre, code { font-family: monospace; }
        pre { white-space: pre-wrap; padding: 8px; }
        table { border-collapse: collapse; }
        th, td { border: 1px solid $foreground; padding: 4px 6px; }
        img { max-width: 100%; height: auto; }
        </style></head><body>$body</body></html>
    """.trimIndent()
}

private fun String.escapeCssString(): String = replace("\\", "\\\\").replace("'", "\\'")

private fun java.awt.Color.toCssHex(): String = "#%02x%02x%02x".format(red, green, blue)

private fun escapeHtml(value: String): String = buildString(value.length) {
    value.forEach { character ->
        append(
            when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\n' -> "<br>"
                else -> character
            },
        )
    }
}
