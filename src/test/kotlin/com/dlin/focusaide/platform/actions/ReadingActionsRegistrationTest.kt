package com.dlin.focusaide.platform.actions

import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.components.service
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.project.Project
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

class ReadingActionsRegistrationTest : BasePlatformTestCase() {
    fun testReaderActionsAreRegisteredInOneGroupWithEffectiveShortcuts() {
        val actionManager = ActionManager.getInstance()
        val group = actionManager.getAction(ACTION_GROUP_ID) as? DefaultActionGroup

        assertNotNull("FocusAide actions must be discoverable as one Keymap group", group)
        assertNotNull(actionManager.getAction(TOGGLE_ACTION_ID))
        assertNotNull(actionManager.getAction(CYCLE_SURFACE_ACTION_ID))
        assertNotNull(actionManager.getAction(PREVIOUS_CHAPTER_ACTION_ID))
        assertNotNull(actionManager.getAction(NEXT_CHAPTER_ACTION_ID))
        assertTrue(
            group!!.getChildren(actionManager).mapNotNull(actionManager::getId).containsAll(
                listOf(
                    TOGGLE_ACTION_ID,
                    CYCLE_SURFACE_ACTION_ID,
                    PREVIOUS_CHAPTER_ACTION_ID,
                    NEXT_CHAPTER_ACTION_ID,
                    PREVIOUS_ACTION_ID,
                    NEXT_ACTION_ID,
                ),
            ),
        )
        assertEffectiveShortcut(TOGGLE_ACTION_ID, KeyEvent.VK_INSERT)
        assertEffectiveShortcut(CYCLE_SURFACE_ACTION_ID, KeyEvent.VK_DELETE)
        assertEffectiveShortcut(PREVIOUS_CHAPTER_ACTION_ID, KeyEvent.VK_HOME)
        assertEffectiveShortcut(NEXT_CHAPTER_ACTION_ID, KeyEvent.VK_END)
        assertEffectiveShortcut(PREVIOUS_ACTION_ID, KeyEvent.VK_PAGE_UP)
        assertEffectiveShortcut(NEXT_ACTION_ID, KeyEvent.VK_PAGE_DOWN)
    }

    fun testCycleSurfaceActionSelectsAndPersistsEachDisplayModeInOrder() {
        val action = requireNotNull(ActionManager.getInstance().getAction(CYCLE_SURFACE_ACTION_ID))
        val settings = service<FocusAideSettings>()
        val originalSurface = settings.selectedSurface
        val event = TestActionEvent.createTestEvent(
            action,
            DataContext { dataId ->
                if (CommonDataKeys.PROJECT.`is`(dataId)) project else null
            },
        )

        try {
            settings.selectedSurface = ReadingSurface.TOOL_WINDOW
            listOf(
                ReadingSurface.DOCUMENTATION_POPUP,
                ReadingSurface.COMPLETION_POPUP,
                ReadingSurface.COMMENT_INLAY,
                ReadingSurface.STATUS_BAR,
                ReadingSurface.TOOL_WINDOW,
            ).forEach { expected ->
                action.actionPerformed(event)
                assertEquals(expected, settings.selectedSurface)
            }
        } finally {
            settings.selectedSurface = originalSurface
        }
    }

    fun testToggleActionRoutesARejectedRequestToReaderFeedback() {
        val rejected = ReadingOutcome.Rejected(
            ReadingOutcome.Rejected.NO_ACTIVE_BOOK,
            "Select a book before reading",
        )
        var requestedProject: Project? = null
        var reportedOutcome: ReadingOutcome.Rejected? = null
        val action = ToggleReaderAction(
            requestToggle = { toggledProject, onRejected ->
                requestedProject = toggledProject
                onRejected(rejected)
            },
            reportRejected = { reportedProject, outcome ->
                assertSame(project, reportedProject)
                reportedOutcome = outcome
            },
        )
        val event = TestActionEvent.createTestEvent(
            action,
            DataContext { dataId ->
                if (CommonDataKeys.PROJECT.`is`(dataId)) project else null
            },
        )
        action.actionPerformed(event)

        assertSame(project, requestedProject)
        assertSame(rejected, reportedOutcome)
    }

    private fun assertEffectiveShortcut(actionId: String, keyCode: Int) {
        val activeKeymap = KeymapManager.getInstance().activeKeymap
        val expected = KeyboardShortcut(
            KeyStroke.getKeyStroke(
                keyCode,
                InputEvent.CTRL_DOWN_MASK,
            ),
            null,
        )
        assertTrue(
            "$actionId must have an effective default shortcut in active Keymap " +
                "${activeKeymap.name}; actual=${activeKeymap.getShortcuts(actionId).contentToString()}, expected=$expected",
            expected in activeKeymap.getShortcuts(actionId),
        )
    }

    private companion object {
        const val ACTION_GROUP_ID = "FocusAide.Actions"
        const val TOGGLE_ACTION_ID = "FocusAide.Toggle"
        const val CYCLE_SURFACE_ACTION_ID = "FocusAide.CycleSurface"
        const val PREVIOUS_CHAPTER_ACTION_ID = "FocusAide.PreviousChapter"
        const val NEXT_CHAPTER_ACTION_ID = "FocusAide.NextChapter"
        const val PREVIOUS_ACTION_ID = "FocusAide.Previous"
        const val NEXT_ACTION_ID = "FocusAide.Next"
    }
}
