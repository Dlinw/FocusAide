package com.dlin.focusaide.platform.actions

import com.dlin.focusaide.application.ReadingOutcome
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ToggleReaderFeedbackTest : BasePlatformTestCase() {
    fun testMissingActiveBookOpensTheLibraryInsteadOfSilentlyIgnoringToggle() {
        var opened = false
        val notifications = mutableListOf<String>()
        val feedback = ToggleReaderFeedback(
            openLibrary = { openedProject ->
                assertSame(project, openedProject)
                opened = true
            },
            notifyRejected = { _, message -> notifications += message },
        )

        feedback.report(
            project,
            ReadingOutcome.Rejected(
                ReadingOutcome.Rejected.NO_ACTIVE_BOOK,
                "Select a book before reading",
            ),
        )

        assertTrue(opened)
        assertTrue(notifications.isEmpty())
    }

    fun testOtherToggleRejectionsAreReportedNonModally() {
        var opened = false
        val notifications = mutableListOf<String>()
        val feedback = ToggleReaderFeedback(
            openLibrary = { opened = true },
            notifyRejected = { notifiedProject, message ->
                assertSame(project, notifiedProject)
                notifications += message
            },
        )

        feedback.report(
            project,
            ReadingOutcome.Rejected("operation-in-progress", "A library operation is still in progress"),
        )

        assertFalse(opened)
        assertEquals(listOf("A library operation is still in progress"), notifications)
    }
}
