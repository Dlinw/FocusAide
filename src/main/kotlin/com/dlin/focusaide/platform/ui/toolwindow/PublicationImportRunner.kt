package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.CancellationProbe
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Service(Service.Level.PROJECT)
internal class PublicationImportRunner(
    private val project: Project,
    private val coroutineScope: CoroutineScope,
) {
    fun launch(
        title: String,
        operation: suspend (CancellationProbe) -> ReadingOutcome,
        onCompleted: (ReadingOutcome) -> Unit,
    ): Job = coroutineScope.launch(Dispatchers.IO) {
        try {
            val outcome = withBackgroundProgress(project, title) {
                val taskContext = currentCoroutineContext()
                operation(CancellationProbe(taskContext::ensureActive))
            }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) onCompleted(outcome)
            }
        } catch (_: CancellationException) {
            // Cancellation is an expected result of the cancellable IDEA progress task.
        }
    }
}
