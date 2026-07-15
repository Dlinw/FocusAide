package com.dlin.focusaide.platform.ui.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ImportReportSchedulingTest : BasePlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false

    fun testPerFileReportDoesNotKeepImportProgressActive() {
        val reportOpened = CountDownLatch(1)
        val closeReport = CountDownLatch(1)
        val completionReturned = CountDownLatch(1)
        var reportWasOnEdt = false
        val callbackExecutor = Executors.newSingleThreadExecutor()

        try {
            val callbacks = callbackExecutor.submit {
                try {
                    scheduleImportReport {
                        reportWasOnEdt = ApplicationManager.getApplication().isDispatchThread
                        reportOpened.countDown()
                        closeReport.await(5, TimeUnit.SECONDS)
                    }
                } finally {
                    completionReturned.countDown()
                }
            }

            assertTrue("The per-file report was not presented", reportOpened.await(5, TimeUnit.SECONDS))
            val completionReturnedWhileReportWasOpen = completionReturned.await(500, TimeUnit.MILLISECONDS)

            closeReport.countDown()
            callbacks.get(5, TimeUnit.SECONDS)
            assertTrue(
                "The per-file report blocked import completion until the report closed",
                completionReturnedWhileReportWasOpen,
            )
            assertTrue("The import report must be presented on EDT", reportWasOnEdt)
        } finally {
            closeReport.countDown()
            callbackExecutor.shutdownNow()
        }
    }
}
