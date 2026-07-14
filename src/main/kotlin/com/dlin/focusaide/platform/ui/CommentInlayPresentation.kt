package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.platform.SurfaceContext
import com.intellij.lang.LanguageCommenters
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import java.awt.Graphics2D
import java.awt.geom.Rectangle2D

internal class CommentInlayPresentation private constructor(
    private val disposable: Disposable,
    val visibleCodePoints: Int,
) : Disposable {
    override fun dispose() = Disposer.dispose(disposable)

    companion object {
        fun show(
            context: SurfaceContext,
            presentation: WindowPresentation,
            onDismiss: () -> Unit,
        ): CommentInlayPresentation? {
            val editor = context.editor ?: return null
            val project = context.project
            val disposable = Disposer.newDisposable("FocusAide comment inlay")
            Disposer.register(project, disposable)
            val line = editor.document.getLineNumber(editor.caretModel.offset)
            val offset = editor.document.getLineEndOffset(line)
            val prefix = commentPrefix(project, editor.document)
            val prefixText = prefix?.let { "$it " }.orEmpty()
            val rawText = presentation.slice.plainText
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\t', ' ')
            val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
            val metrics = editor.contentComponent.getFontMetrics(font)
            val availableWidth = (
                editor.scrollingModel.visibleArea.width - editor.offsetToXY(offset).x - 16
                ).coerceAtLeast(metrics.stringWidth("..."))
            val fitted = rawText.fitToWidth(
                metrics,
                (availableWidth - metrics.stringWidth(prefixText)).coerceAtLeast(metrics.stringWidth("...")),
            )
            val text = prefixText + fitted.text
            val inlay = editor.inlayModel.addAfterLineEndElement(
                offset,
                true,
                CommentRenderer(text),
            ) ?: run {
                Disposer.dispose(disposable)
                return null
            }
            Disposer.register(disposable, inlay)

            editor.document.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) = dismissLater(project, onDismiss)
            }, disposable)
            project.messageBus.connect(disposable).subscribe(
                FileEditorManagerListener.FILE_EDITOR_MANAGER,
                object : FileEditorManagerListener {
                    override fun selectionChanged(event: FileEditorManagerEvent) = dismissLater(project, onDismiss)
                },
            )
            return CommentInlayPresentation(disposable, fitted.visibleCodePoints)
        }

        private fun commentPrefix(project: Project, document: com.intellij.openapi.editor.Document): String? =
            ReadAction.computeBlocking<String?, RuntimeException> {
                val language = PsiDocumentManager.getInstance(project).getPsiFile(document)?.language
                    ?: return@computeBlocking null
                LanguageCommenters.INSTANCE.forLanguage(language)?.lineCommentPrefix
            }

        private fun dismissLater(project: Project, callback: () -> Unit) {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) callback()
            }
        }
    }
}

private class CommentRenderer(
    private val text: String,
) : EditorCustomElementRenderer {
    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val editor = inlay.editor
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        return editor.contentComponent.getFontMetrics(font).stringWidth(text).coerceAtLeast(1)
    }

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics2D,
        targetRegion: Rectangle2D,
        textAttributes: TextAttributes,
    ) {
        val editor = inlay.editor
        val scheme = editor.colorsScheme
        val font = scheme.getFont(EditorFontType.PLAIN)
        val metrics = editor.contentComponent.getFontMetrics(font)
        val foreground = scheme.attributes(DefaultLanguageHighlighterColors.LINE_COMMENT).foregroundColor
            ?: scheme.defaultForeground
        val copy = g.create() as Graphics2D
        try {
            copy.font = font
            copy.color = foreground
            val baseline = targetRegion.y + (targetRegion.height - metrics.height) / 2.0 + metrics.ascent
            copy.drawString(text, targetRegion.x.toFloat(), baseline.toFloat())
        } finally {
            copy.dispose()
        }
    }
}

private fun EditorColorsScheme.attributes(key: TextAttributesKey): TextAttributes =
    getAttributes(key) ?: TextAttributes()

private data class FittedText(
    val text: String,
    val visibleCodePoints: Int,
)

private fun String.fitToWidth(metrics: java.awt.FontMetrics, maximumWidth: Int): FittedText {
    val totalCodePoints = codePointCount(0, length)
    if (metrics.stringWidth(this) <= maximumWidth) return FittedText(this, totalCodePoints)
    val suffix = "..."
    var low = 0
    var high = totalCodePoints
    while (low < high) {
        val middle = (low + high + 1) / 2
        val endOffset = offsetByCodePoints(0, middle)
        if (metrics.stringWidth(substring(0, endOffset) + suffix) <= maximumWidth) {
            low = middle
        } else {
            high = middle - 1
        }
    }
    return FittedText(substring(0, offsetByCodePoints(0, low)).trimEnd() + suffix, low)
}
