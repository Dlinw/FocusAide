package com.dlin.focusaide.platform.actions

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction

abstract class FocusAideProjectAction : DumbAwareAction() {
    final override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    final override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }
}

class ToggleReaderAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let(service<SurfaceCoordinator>()::toggleAsync)
    }
}

class PreviousFragmentAction : FocusAideProjectAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { service<SurfaceCoordinator>().navigateAsync(it, NavigationDirection.PREVIOUS) }
    }
}

class NextFragmentAction : FocusAideProjectAction() {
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
