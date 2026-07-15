package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.CancellationProbe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class PublicationImportRunnerTest : BasePlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false

    fun testImportWorkRunsOutsideEdtAndCompletionReturnsToEdt() {
        val operationWasOnEdt = AtomicBoolean(true)
        val completionWasOnEdt = AtomicBoolean(false)
        val expected = ReadingOutcome.Rejected("test-result", "Completed")

        val job = project.service<PublicationImportRunner>().launch(
            title = "Test publication import",
            operation = { cancellationProbe ->
                cancellationProbe.checkCanceled()
                operationWasOnEdt.set(ApplicationManager.getApplication().isDispatchThread)
                expected
            },
            onCompleted = { outcome ->
                assertSame(expected, outcome)
                completionWasOnEdt.set(ApplicationManager.getApplication().isDispatchThread)
            },
        )

        runBlocking {
            withTimeout(10_000) { job.join() }
        }

        assertFalse("Publication parsing must not run on EDT", operationWasOnEdt.get())
        assertTrue("Import completion must update Swing on EDT", completionWasOnEdt.get())
    }

    fun testCancellingImportSkipsCompletion() {
        val operationStarted = CountDownLatch(1)
        val completionCalled = AtomicBoolean(false)

        val job = project.service<PublicationImportRunner>().launch(
            title = "Cancellable publication import",
            operation = { cancellationProbe ->
                operationStarted.countDown()
                waitUntilCancelled(cancellationProbe)
            },
            onCompleted = { completionCalled.set(true) },
        )

        assertTrue("Import operation did not start", operationStarted.await(10, TimeUnit.SECONDS))
        job.cancel()
        runBlocking {
            withTimeout(10_000) { job.join() }
        }

        assertFalse("Cancelled imports must not run completion UI", completionCalled.get())
    }
}

private fun waitUntilCancelled(cancellationProbe: CancellationProbe): Nothing {
    while (true) {
        cancellationProbe.checkCanceled()
        Thread.sleep(10)
    }
}
