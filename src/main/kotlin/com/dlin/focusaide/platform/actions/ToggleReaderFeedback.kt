package com.dlin.focusaide.platform.actions

import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.platform.FocusAideBundle
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

internal class ToggleReaderFeedback(
    private val openLibrary: (Project) -> Unit = { project ->
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show()
    },
    private val notifyRejected: (Project, String) -> Unit = { project, message ->
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(FocusAideBundle.message("error.title"), message, NotificationType.WARNING)
            .notify(project)
    },
) {
    fun report(project: Project, outcome: ReadingOutcome.Rejected) {
        if (project.isDisposed) return
        if (outcome.requiresBookSelection) {
            openLibrary(project)
        } else {
            notifyRejected(project, outcome.message)
        }
    }

    private companion object {
        const val TOOL_WINDOW_ID = "FocusAide"
        const val NOTIFICATION_GROUP_ID = "FocusAide"
    }
}
