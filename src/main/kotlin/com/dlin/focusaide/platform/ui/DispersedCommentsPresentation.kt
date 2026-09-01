package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.platform.SurfaceContext
import com.dlin.focusaide.platform.settings.DispersedCommentDistribution
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.util.Disposer
import java.awt.Cursor
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Timer

internal class DispersedCommentsPresentation private constructor(
    private val rootDisposable: Disposable,
    val editor: Editor,
    private val originalVerticalOffset: Int,
) : Disposable {
    private val blockInlays = mutableListOf<Inlay<*>>()
    private val imagePreview = DispersedImagePreview(editor)
    private val dismissed = AtomicBoolean()
    private val disposed = AtomicBoolean()
    private var anchors = emptyList<DispersedEditorAnchor>()

    init {
        Disposer.register(rootDisposable) { cleanup(restoreViewport = false) }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        cleanup(restoreViewport = true)
        Disposer.dispose(rootDisposable)
    }

    private fun cleanup(restoreViewport: Boolean) {
        disposed.set(true)
        imagePreview.dispose()
        blockInlays.toList().forEach { if (it.isValid) it.dispose() }
        blockInlays.clear()
        if (!editor.isDisposed) editor.contentComponent.cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
        if (restoreViewport && !editor.isDisposed) editor.scrollingModel.scrollVertically(originalVerticalOffset)
    }

    private fun replaceRows(rows: List<DispersedPlannedRow>) {
        blockInlays.toList().forEach { if (it.isValid) it.dispose() }
        blockInlays.clear()
        editor.inlayModel.execute(true) {
            rows.forEach { row ->
                val renderer: DispersedRowRenderer = when (val content = row.content) {
                    is DispersedRowContent.Text -> DispersedTextRowRenderer(row.anchor.indentPixels, content.text)
                    is DispersedRowContent.Image -> DispersedImageRowRenderer(
                        row.anchor.indentPixels,
                        content.image,
                        content.label,
                    )
                }
                editor.inlayModel.addBlockElement(
                    row.anchor.offset,
                    false,
                    true,
                    0,
                    renderer,
                )?.let(blockInlays::add)
            }
        }
    }

    private fun dismissLater(callback: () -> Unit) {
        if (!dismissed.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater(callback)
    }

    private fun rebuild(
        presentation: WindowPresentation,
        densityPercent: Int,
        distribution: DispersedCommentDistribution,
        fileIdentity: String,
        reflow: Boolean,
        onMeasured: (ReadingLocator, ReadingLocator?) -> Unit,
    ): Boolean {
        val plan = if (reflow) {
            DispersedCommentsLayoutPlanner.reflow(
                editor = editor,
                anchors = anchors,
                content = presentation.slice.structuredContent,
                start = presentation.slice.startInclusive,
            )
        } else {
            DispersedCommentsLayoutPlanner.initialPlan(
                editor = editor,
                densityPercent = densityPercent,
                distribution = distribution,
                fileIdentity = fileIdentity,
                content = presentation.slice.structuredContent,
                start = presentation.slice.startInclusive,
            )
        }
        if (plan.rows.isEmpty()) return false
        if (!reflow) anchors = plan.anchors
        replaceRows(plan.rows)
        onMeasured(plan.endExclusive, plan.previousPageStart)
        return true
    }

    sealed interface ShowResult {
        data class Shown(val presentation: DispersedCommentsPresentation) : ShowResult
        data class Rejected(val message: String) : ShowResult
    }

    companion object {
        fun show(
            context: SurfaceContext,
            presentation: WindowPresentation,
            densityPercent: Int,
            distribution: DispersedCommentDistribution,
            onMeasured: (ReadingLocator, ReadingLocator?) -> Unit,
            onDismiss: () -> Unit,
        ): ShowResult {
            val editor = context.editor ?: return ShowResult.Rejected(
                FocusAideBundle.message("dispersedComments.unsupportedEditor"),
            )
            val virtualFile = FileDocumentManager.getInstance().getFile(editor.document)
            if (editor.editorKind != EditorKind.MAIN_EDITOR || virtualFile?.fileType?.isBinary == true) {
                return ShowResult.Rejected(FocusAideBundle.message("dispersedComments.unsupportedEditor"))
            }
            val root = Disposer.newDisposable("FocusAide dispersed comments")
            Disposer.register(context.project, root)
            val shown = DispersedCommentsPresentation(
                rootDisposable = root,
                editor = editor,
                originalVerticalOffset = editor.scrollingModel.verticalScrollOffset,
            )
            val fileIdentity = virtualFile?.url ?: "editor:${System.identityHashCode(editor)}"
            val reflowTimer = Timer(REFLOW_DELAY_MILLIS) {
                if (!editor.isDisposed) {
                    shown.rebuild(presentation, densityPercent, distribution, fileIdentity, reflow = true, onMeasured)
                }
            }.apply { isRepeats = false }
            Disposer.register(root) { reflowTimer.stop() }

            if (!shown.rebuild(presentation, densityPercent, distribution, fileIdentity, reflow = false, onMeasured)) {
                shown.dispose()
                return ShowResult.Rejected(FocusAideBundle.message("dispersedComments.noCapacity"))
            }
            editor.scrollingModel.scrollVertically(0)
            editor.document.addDocumentListener(object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) = shown.dismissLater(onDismiss)
            }, root)
            context.project.messageBus.connect(root).subscribe(
                FileEditorManagerListener.FILE_EDITOR_MANAGER,
                object : FileEditorManagerListener {
                    override fun selectionChanged(event: FileEditorManagerEvent) {
                        if (event.oldFile != event.newFile) shown.dismissLater(onDismiss)
                    }
                },
            )
            editor.contentComponent.addComponentListener(object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) = reflowTimer.restart()
            }.also { listener ->
                Disposer.register(root) { editor.contentComponent.removeComponentListener(listener) }
            })
            val fontListener = java.beans.PropertyChangeListener { reflowTimer.restart() }
            editor.contentComponent.addPropertyChangeListener("font", fontListener)
            Disposer.register(root) { editor.contentComponent.removePropertyChangeListener("font", fontListener) }
            val mouseHandler = object : EditorMouseListener, EditorMouseMotionListener {
                override fun mouseMoved(event: EditorMouseEvent) {
                    val inlay = event.inlay
                    val renderer = inlay?.renderer as? DispersedImageRowRenderer
                    if (renderer == null || !renderer.contains(inlay, event.mouseEvent.point)) {
                        editor.contentComponent.cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
                        shown.imagePreview.scheduleClose()
                    } else {
                        editor.contentComponent.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        shown.imagePreview.hover(renderer.image, event.mouseEvent.point)
                    }
                }

                override fun mouseClicked(event: EditorMouseEvent) {
                    val inlay = event.inlay ?: return
                    val renderer = inlay.renderer as? DispersedImageRowRenderer ?: return
                    if (!renderer.contains(inlay, event.mouseEvent.point)) return
                    shown.imagePreview.open(renderer.image, event.mouseEvent.point)
                    event.consume()
                }

                override fun mouseExited(event: EditorMouseEvent) = shown.imagePreview.scheduleClose()
            }
            editor.addEditorMouseListener(mouseHandler, root)
            editor.addEditorMouseMotionListener(mouseHandler, root)
            return ShowResult.Shown(shown)
        }
    }
}

private const val REFLOW_DELAY_MILLIS = 200
