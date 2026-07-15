package com.dlin.focusaide.platform.settings

import com.dlin.focusaide.platform.FocusAideBundle
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.KeymapUtil

internal data class FocusAideShortcutSetting(
    val actionId: String,
    val displayName: String,
)

internal object FocusAideShortcutSettings {
    const val KEYMAP_CONFIGURABLE_ID = "preferences.keymap"
    private const val ACTION_GROUP_ID = "FocusAide.Actions"

    fun displayedActions(actionManager: ActionManager = ActionManager.getInstance()): List<FocusAideShortcutSetting> {
        val group = actionManager.getAction(ACTION_GROUP_ID) as? DefaultActionGroup ?: return emptyList()
        return group.getChildren(actionManager).mapNotNull { action ->
            val actionId = actionManager.getId(action) ?: return@mapNotNull null
            FocusAideShortcutSetting(
                actionId = actionId,
                displayName = action.templatePresentation.text ?: actionId,
            )
        }
    }

    fun currentShortcutText(
        actionId: String,
        shortcutText: (String) -> String = ::activeKeymapShortcutText,
    ): String = shortcutText(actionId).ifBlank {
        FocusAideBundle.message("settings.shortcuts.unassigned")
    }

    private fun activeKeymapShortcutText(actionId: String): String = KeymapUtil.getShortcutsText(
        KeymapManager.getInstance().activeKeymap.getShortcuts(actionId),
    )
}
