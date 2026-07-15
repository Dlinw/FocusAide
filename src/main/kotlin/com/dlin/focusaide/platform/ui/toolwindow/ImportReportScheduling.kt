package com.dlin.focusaide.platform.ui.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState

internal fun scheduleImportReport(report: () -> Unit) {
    ApplicationManager.getApplication().invokeLater(report, ModalityState.any())
}
