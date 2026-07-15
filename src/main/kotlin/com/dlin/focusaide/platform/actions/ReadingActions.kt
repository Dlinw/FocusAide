package com.dlin.focusaide.platform.actions

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project

internal const val TOGGLE_READER_ACTION_ID = "FocusAide.Toggle"
internal const val CYCLE_SURFACE_ACTION_ID = "FocusAide.CycleSurface"
internal const val PREVIOUS_CHAPTER_ACTION_ID = "FocusAide.PreviousChapter"
internal const val NEXT_CHAPTER_ACTION_ID = "FocusAide.NextChapter"
internal const val PREVIOUS_PAGE_ACTION_ID = "FocusAide.Previous"
internal const val NEXT_PAGE_ACTION_ID = "FocusAide.Next"

abstract class FocusAideProjectAction : DumbAwareAction() {
    final override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    final override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }
}

class ToggleReaderAction internal constructor(
    private val requestToggle: (Project, (ReadingOutcome.Rejected) -> Unit) -> Unit,
    private val reportRejected: (Project, ReadingOutcome.Rejected) -> Unit,
) : FocusAideProjectAction() {
    constructor() : this(
        requestToggle = { project, onRejected ->
            service<SurfaceCoordinator>().toggleAsync(project, onRejected)
        },
        reportRejected = ToggleReaderFeedback()::report,
    )

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        requestToggle(project) { outcome ->
            reportRejected(project, outcome)
        }
    }
}

class CycleSurfaceAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val settings = service<FocusAideSettings>()
        service<SurfaceCoordinator>().switchSurfaceIfVisibleAsync(project, settings.selectedSurface.nextSurface())
    }
}

private fun ReadingSurface.nextSurface(): ReadingSurface =
    ReadingSurface.entries[(ordinal + 1) % ReadingSurface.entries.size]

class PreviousChapterAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().navigateChapterAsync(it, NavigationDirection.PREVIOUS) }
    }
}

class NextChapterAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().navigateChapterAsync(it, NavigationDirection.NEXT) }
    }
}

class PreviousPageAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().navigateAsync(it, NavigationDirection.PREVIOUS) }
    }
}

class NextPageAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().navigateAsync(it, NavigationDirection.NEXT) }
    }
}

class HideAllAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        service<SurfaceCoordinator>().hideAll()
    }
}

abstract class ShowSurfaceAction(
    private val surface: ReadingSurface,
) : FocusAideProjectAction() {
    final override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().showAsync(it, surface) }
    }
}

class ShowToolWindowAction : ShowSurfaceAction(ReadingSurface.TOOL_WINDOW)
class ShowDocumentationAction : ShowSurfaceAction(ReadingSurface.DOCUMENTATION_POPUP)
class ShowCompletionAction : ShowSurfaceAction(ReadingSurface.COMPLETION_POPUP)
class ShowCommentAction : ShowSurfaceAction(ReadingSurface.COMMENT_INLAY)
class ShowStatusAction : ShowSurfaceAction(ReadingSurface.STATUS_BAR)
