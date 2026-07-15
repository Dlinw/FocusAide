package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.platform.PageScrollResult
import com.dlin.focusaide.platform.ui.ReaderHtmlComposer
import com.dlin.focusaide.platform.ui.installSanitizedDataImageEditorKit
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
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.swing.ScrollPaneConstants
import javax.swing.event.HyperlinkEvent
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel

internal interface RichReadingPane : Disposable {
    val component: JComponent
    fun render(slice: ReadingSlice, style: RichReadingStyle = RichReadingStyle.ideDefault())
    fun clear()
    fun setViewportListener(listener: (Double) -> Unit)
    fun scrollPage(direction: NavigationDirection, onResult: (PageScrollResult) -> Unit)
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
    private val pageScrollQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val documentUrls = ReaderDocumentUrls()
    private val pageScrollRevision = AtomicLong()
    private val pendingPageScrolls = ConcurrentHashMap<Long, (PageScrollResult) -> Unit>()
    private var viewportListener: (Double) -> Unit = {}
    @Volatile
    private var initialViewportFraction = 0.0
    @Volatile
    private var documentReady = false
    private val loadHandler = object : CefLoadHandlerAdapter() {
        override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
            if (!frame.isMain) return
            documentReady = true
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
        ): Boolean = shouldBlockReaderNavigation(
            rawUrl = request.url,
            isMainFrame = frame.isMain,
            userGesture = userGesture,
            isRedirect = isRedirect,
            isReaderDocument = documentUrls::owns,
            onInternalLink = onInternalLink,
            onExternalLink = onExternalLink,
        )

        override fun onOpenURLFromTab(
            cefBrowser: CefBrowser,
            frame: CefFrame,
            targetUrl: String,
            userGesture: Boolean,
        ): Boolean {
            notifyReaderLink(targetUrl, onInternalLink, onExternalLink)
            return true
        }
    }

    init {
        viewportQuery.addHandler { raw ->
            raw.toDoubleOrNull()?.let { ratio ->
                UIUtil.invokeLaterIfNeeded { viewportListener(ratio.coerceIn(0.0, 1.0)) }
            }
            null
        }
        pageScrollQuery.addHandler { raw ->
            val separator = raw.indexOf(':')
            val requestId = raw.substring(0, separator.coerceAtLeast(0)).toLongOrNull()
            val result = raw.substring(separator + 1).let { value ->
                runCatching { PageScrollResult.valueOf(value) }.getOrDefault(PageScrollResult.NOT_READY)
            }
            requestId?.let(pendingPageScrolls::remove)?.let { callback ->
                UIUtil.invokeLaterIfNeeded { callback(result) }
            }
            null
        }
        browser.jbCefClient.addLoadHandler(loadHandler, browser.cefBrowser)
        browser.jbCefClient.addRequestHandler(requestHandler, browser.cefBrowser)
    }

    override val component: JComponent = browser.component

    override fun render(slice: ReadingSlice, style: RichReadingStyle) {
        cancelPendingPageScrolls()
        documentReady = false
        initialViewportFraction = slice.initialViewportFraction
        browser.loadHTML(themedHtml(slice, style), documentUrls.next())
    }

    override fun clear() {
        cancelPendingPageScrolls()
        documentReady = false
        initialViewportFraction = 0.0
        browser.loadHTML(themedHtml(null, RichReadingStyle.ideDefault()), documentUrls.next())
    }

    override fun setViewportListener(listener: (Double) -> Unit) {
        viewportListener = listener
    }

    override fun scrollPage(direction: NavigationDirection, onResult: (PageScrollResult) -> Unit) {
        if (!documentReady) {
            onResult(PageScrollResult.NOT_READY)
            return
        }
        val requestId = pageScrollRevision.incrementAndGet()
        pendingPageScrolls[requestId] = onResult
        val callback = pageScrollQuery.inject("String(result)")
        val sign = if (direction == NavigationDirection.PREVIOUS) -1 else 1
        browser.cefBrowser.executeJavaScript(
            """
            (() => {
              const maximum = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
              const current = Math.max(0, Math.min(maximum, window.scrollY));
              const distance = Math.max(1, window.innerHeight - 32);
              const target = Math.max(0, Math.min(maximum, current + ($sign * distance)));
              const status = Math.abs(target - current) < 1 ? 'BOUNDARY' : 'SCROLLED';
              if (status === 'SCROLLED') window.scrollTo(0, target);
              requestAnimationFrame(() => {
                const result = '$requestId:' + status;
                $callback;
              });
            })();
            """.trimIndent(),
            browser.cefBrowser.url,
            0,
        )
    }

    override fun dispose() {
        browser.jbCefClient.removeLoadHandler(loadHandler, browser.cefBrowser)
        browser.jbCefClient.removeRequestHandler(requestHandler, browser.cefBrowser)
        cancelPendingPageScrolls()
        pageScrollQuery.dispose()
        viewportQuery.dispose()
        browser.dispose()
    }

    private fun cancelPendingPageScrolls() {
        pendingPageScrolls.values.toList().also { pendingPageScrolls.clear() }.forEach { callback ->
            UIUtil.invokeLaterIfNeeded { callback(PageScrollResult.NOT_READY) }
        }
    }

}

internal class ReaderDocumentUrls(
    private val namespace: String = UUID.randomUUID().toString(),
) {
    private val revision = AtomicLong()
    private val allowedPrefix = "file:///focusaide-reader/$namespace/"

    init {
        require(namespace.matches(NAMESPACE_PATTERN))
    }

    fun next(): String = "$allowedPrefix${revision.incrementAndGet()}.html"

    fun owns(rawUrl: String): Boolean {
        if (!rawUrl.startsWith(allowedPrefix)) return false
        return rawUrl.removePrefix(allowedPrefix).matches(DOCUMENT_NAME_PATTERN)
    }

    companion object {
        private val NAMESPACE_PATTERN = Regex("[A-Za-z0-9-]+")
        private val DOCUMENT_NAME_PATTERN = Regex("[1-9][0-9]*\\.html")
    }
}

internal fun shouldBlockReaderNavigation(
    rawUrl: String,
    isMainFrame: Boolean,
    userGesture: Boolean,
    isRedirect: Boolean,
    isReaderDocument: (String) -> Boolean,
    onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit,
    onExternalLink: (String) -> Unit,
): Boolean {
    if (notifyReaderLink(rawUrl, onInternalLink, onExternalLink)) return true
    val automaticMainDocument = isMainFrame && !userGesture && !isRedirect
    return !automaticMainDocument ||
        !(rawUrl.equals("about:blank", ignoreCase = true) || isReaderDocument(rawUrl))
}

private fun notifyReaderLink(
    rawUrl: String,
    onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit,
    onExternalLink: (String) -> Unit,
): Boolean {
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
    return false
}

internal class SwingReadingPane(
    private val onExternalLink: (String) -> Unit = {},
    private val onInternalLink: (com.dlin.focusaide.platform.ui.ExternalLinkSupport.SpineLinkTarget) -> Unit = {},
) : RichReadingPane {
    private val editor = object : JEditorPane("text/html", "") {
        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean = false

        override fun getMinimumSize(): Dimension = super.getMinimumSize().apply { width = 0 }
    }.apply {
        isEditable = false
        isOpaque = true
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        installSanitizedDataImageEditorKit()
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
    private val scrollPane = JBScrollPane(editor).apply {
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
    }
    private var viewportListener: (Double) -> Unit = {}
    private var layoutReady = false
    override val component: JComponent = JPanel(BorderLayout()).apply {
        add(scrollPane, BorderLayout.CENTER)
    }

    init {
        scrollPane.viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) {
                editor.revalidate()
                editor.repaint()
            }
        })
        scrollPane.verticalScrollBar.addAdjustmentListener { event ->
            val bar = event.adjustable
            val scrollable = (bar.maximum - bar.visibleAmount).coerceAtLeast(1)
            viewportListener((bar.value.toDouble() / scrollable).coerceIn(0.0, 1.0))
        }
    }

    override fun render(slice: ReadingSlice, style: RichReadingStyle) {
        layoutReady = false
        editor.text = themedHtml(slice, style)
        editor.caretPosition = 0
        UIUtil.invokeLaterIfNeeded {
            val bar = scrollPane.verticalScrollBar
            val maximum = (bar.maximum - bar.visibleAmount).coerceAtLeast(0)
            bar.value = (maximum * slice.initialViewportFraction.coerceIn(0.0, 1.0)).toInt()
            layoutReady = true
        }
    }

    override fun clear() {
        layoutReady = false
        editor.text = themedHtml(null, RichReadingStyle.ideDefault())
    }

    override fun setViewportListener(listener: (Double) -> Unit) {
        viewportListener = listener
    }

    override fun scrollPage(direction: NavigationDirection, onResult: (PageScrollResult) -> Unit) {
        val scrollBar = scrollPane.verticalScrollBar
        val maximumValue = (scrollBar.maximum - scrollBar.visibleAmount).coerceAtLeast(scrollBar.minimum)
        if (maximumValue <= scrollBar.minimum && !layoutReady) {
            onResult(PageScrollResult.NOT_READY)
            return
        }
        val sign = if (direction == NavigationDirection.PREVIOUS) -1 else 1
        val unit = scrollBar.getUnitIncrement(sign).coerceAtLeast(16)
        val distance = (scrollBar.visibleAmount - unit).coerceAtLeast(unit)
        val target = (scrollBar.value + sign * distance).coerceIn(scrollBar.minimum, maximumValue)
        if (target == scrollBar.value) {
            onResult(PageScrollResult.BOUNDARY)
            return
        }
        scrollBar.value = target
        onResult(PageScrollResult.SCROLLED)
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
    return ReaderHtmlComposer.compose(
        contentHtml = body,
        themeCss = """
        html, body { background: $background; color: $foreground; }
        body { font-family: '${style.fontFamily.escapeCssString()}'; font-size: ${style.fontSize}px; line-height: ${style.lineSpacing}; padding: 16px 20px; }
        h1, h2, h3, h4, h5, h6 { color: $foreground; }
        a { color: $foreground; text-decoration: underline; }
        pre, code { font-family: monospace; }
        pre { white-space: pre-wrap; padding: 8px; }
        table { border-collapse: collapse; }
        th, td { border: 1px solid $foreground; padding: 4px 6px; }
        img { max-width: 100%; height: auto; }
        """.trimIndent(),
    )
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
