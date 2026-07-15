package com.dlin.focusaide.platform.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.AbstractButton
import javax.swing.JLabel

class FocusAideShortcutSettingsTest : BasePlatformTestCase() {
    fun testSettingsExposeEveryReaderActionAndUseCurrentKeymapText() {
        assertEquals(
            setOf(
                "FocusAide.Toggle",
                "FocusAide.CycleSurface",
                "FocusAide.PreviousChapter",
                "FocusAide.NextChapter",
                "FocusAide.Previous",
                "FocusAide.Next",
                "FocusAide.HideAll",
                "FocusAide.ShowToolWindow",
                "FocusAide.ShowDocumentation",
                "FocusAide.ShowCompletion",
                "FocusAide.ShowComment",
                "FocusAide.ShowStatus",
            ),
            FocusAideShortcutSettings.displayedActions().mapTo(linkedSetOf()) { it.actionId },
        )

        assertTrue(FocusAideShortcutSettings.displayedActions().all { it.displayName.isNotBlank() })

        assertEquals(
            "Ctrl+Alt+Shift+R",
            FocusAideShortcutSettings.currentShortcutText("FocusAide.Toggle") { "Ctrl+Alt+Shift+R" },
        )
        assertEquals(
            com.dlin.focusaide.platform.FocusAideBundle.message("settings.shortcuts.unassigned"),
            FocusAideShortcutSettings.currentShortcutText("FocusAide.ShowToolWindow") { "" },
        )
    }

    fun testSettingsPanelShowsActionNamesCurrentShortcutsAndKeymapLink() {
        val configurable = FocusAideConfigurable()
        try {
            val component = requireNotNull(configurable.createComponent())
            val visibleTexts = component.collectTexts()
            val shortcuts = FocusAideShortcutSettings.displayedActions()

            shortcuts.forEach { shortcut ->
                assertTrue(
                    "Settings did not show ${shortcut.displayName}",
                    shortcut.displayName in visibleTexts,
                )
            }
            listOf("FocusAide.Toggle", "FocusAide.CycleSurface").forEach { actionId ->
                assertTrue(
                    "Settings did not show the active Keymap shortcut for $actionId",
                    FocusAideShortcutSettings.currentShortcutText(actionId) in visibleTexts,
                )
            }
            assertTrue(
                com.dlin.focusaide.platform.FocusAideBundle.message("settings.shortcuts.configure") in visibleTexts,
            )
        } finally {
            configurable.disposeUIResources()
        }
    }
}

private fun Component.collectTexts(): List<String> = buildList {
    when (this@collectTexts) {
        is JLabel -> text?.let(::add)
        is AbstractButton -> text?.let(::add)
    }
    if (this@collectTexts is Container) {
        components.flatMapTo(this) { it.collectTexts() }
    }
}
