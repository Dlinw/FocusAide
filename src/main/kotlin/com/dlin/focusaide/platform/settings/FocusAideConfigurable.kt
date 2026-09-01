package com.dlin.focusaide.platform.settings

import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.platform.ReadingApplicationService
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.panel
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.awt.Component
import javax.swing.DefaultListCellRenderer
import javax.swing.JLabel
import javax.swing.JList

class FocusAideConfigurable : BoundConfigurable(FocusAideBundle.message("settings.displayName")) {
    private val shortcutLabels = mutableMapOf<String, JLabel>()

    override fun createPanel() = panel {
        val settings = service<FocusAideSettings>()

        row(FocusAideBundle.message("settings.dataDirectory")) {
            textField()
                .align(AlignX.FILL)
                .bindText(
                    { settings.resolveDataDirectory().toString() },
                    { requested -> migrateDataDirectory(settings, requested) },
                )
                .comment(
                    FocusAideBundle.message(
                        "settings.dataDirectory.comment",
                        System.getProperty("user.home"),
                    ),
                )
        }

        row {
            checkBox(FocusAideBundle.message("settings.autoHide"))
                .bindSelected(settings::autoHideOnDeactivation)
        }

        row(FocusAideBundle.message("settings.surface")) {
            comboBox(ReadingSurface.entries)
                .bindItem(
                    { settings.selectedSurface },
                    { selected -> selected?.let { settings.selectedSurface = it } },
                )
                .applyToComponent { renderer = ReadingSurfaceRenderer() }
        }

        row(FocusAideBundle.message("settings.toolWindowFontSize")) {
            spinner(8..36, 1)
                .bindIntValue(
                    {
                        settings.toolWindowFontSize.takeIf { it > 0 }
                            ?: EditorColorsManager.getInstance().globalScheme.editorFontSize
                    },
                    { value -> settings.toolWindowFontSize = value },
                )
        }

        row(FocusAideBundle.message("settings.toolWindowLineSpacing")) {
            spinner(100..250, 5)
                .bindIntValue(settings::toolWindowLineSpacingPercent)
                .comment(FocusAideBundle.message("settings.toolWindowLineSpacing.comment"))
        }

        group(FocusAideBundle.message("settings.dispersedComments")) {
            row(FocusAideBundle.message("settings.dispersedComments.density")) {
                spinner(10..100, 5)
                    .bindIntValue(settings::dispersedCommentDensityPercent)
                    .comment(FocusAideBundle.message("settings.dispersedComments.density.comment"))
            }
            row(FocusAideBundle.message("settings.dispersedComments.distribution")) {
                comboBox(DispersedCommentDistribution.entries)
                    .bindItem(
                        { settings.dispersedCommentDistribution },
                        { selected -> selected?.let { settings.dispersedCommentDistribution = it } },
                    )
                    .applyToComponent { renderer = DispersedDistributionRenderer() }
            }
        }

        group(FocusAideBundle.message("settings.shortcuts")) {
            FocusAideShortcutSettings.displayedActions().forEach { shortcut ->
                row(shortcut.displayName) {
                    label(FocusAideShortcutSettings.currentShortcutText(shortcut.actionId))
                        .applyToComponent { shortcutLabels[shortcut.actionId] = this }
                }
            }
            row {
                button(FocusAideBundle.message("settings.shortcuts.configure")) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(
                        null,
                        FocusAideShortcutSettings.KEYMAP_CONFIGURABLE_ID,
                    )
                    refreshShortcutLabels()
                }
                comment(FocusAideBundle.message("settings.shortcuts.comment"))
            }
        }
    }

    override fun disposeUIResources() {
        shortcutLabels.clear()
        super.disposeUIResources()
    }

    override fun apply() {
        super.apply()
        val settings = service<FocusAideSettings>()
        com.intellij.openapi.project.ProjectManager.getInstance().openProjects.forEach { project ->
            service<SurfaceCoordinator>().switchSurfaceIfVisibleAsync(project, settings.selectedSurface)
        }
    }

    private fun refreshShortcutLabels() {
        shortcutLabels.forEach { (actionId, label) ->
            label.text = FocusAideShortcutSettings.currentShortcutText(actionId)
        }
    }

    private fun migrateDataDirectory(settings: FocusAideSettings, requested: String) {
        val application = service<ReadingApplicationService>()
        fun runOperation(intent: ReadingIntent): ReadingOutcome {
            lateinit var outcome: ReadingOutcome
            val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
                { outcome = application.handle(intent) },
                FocusAideBundle.message("settings.migration.progress"),
                true,
                null,
            )
            if (!completed) throw ConfigurationException(FocusAideBundle.message("settings.migration.cancelled"))
            return outcome
        }
        val updater = DataDirectorySettingsUpdater(
            settings = settings,
            migrate = { target ->
                runOperation(
                    ReadingIntent.MigrateDataDirectory(
                        targetDirectory = target,
                        cancellationProbe = CancellationProbe(ProgressManager::checkCanceled),
                    ),
                )
            },
            confirmUseExisting = { existing ->
                Messages.showYesNoDialog(
                    FocusAideBundle.message("settings.migration.conflict.prompt", existing),
                    FocusAideBundle.message("settings.displayName"),
                    FocusAideBundle.message("settings.migration.useExisting"),
                    Messages.getCancelButton(),
                    Messages.getQuestionIcon(),
                ) == Messages.YES
            },
            useExisting = { target ->
                runOperation(
                    ReadingIntent.UseExistingDataDirectory(
                        targetDirectory = target,
                        cancellationProbe = CancellationProbe(ProgressManager::checkCanceled),
                    ),
                )
            },
        )
        val leftover = try {
            updater.apply(requested)
        } finally {
            service<SurfaceCoordinator>().synchronizeLibraryStateAsync()
        }
        if (leftover != null) {
            Messages.showWarningDialog(
                FocusAideBundle.message("settings.migration.leftover", leftover),
                FocusAideBundle.message("settings.displayName"),
            )
        }
    }
}

private class ReadingSurfaceRenderer : DefaultListCellRenderer() {
    override fun getListCellRendererComponent(
        list: JList<*>?,
        value: Any?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus).also {
        text = when (value as? ReadingSurface) {
            ReadingSurface.TOOL_WINDOW -> FocusAideBundle.message("surface.toolWindow")
            ReadingSurface.DOCUMENTATION_POPUP -> FocusAideBundle.message("surface.documentation")
            ReadingSurface.COMPLETION_POPUP -> FocusAideBundle.message("surface.completion")
            ReadingSurface.COMMENT_INLAY -> FocusAideBundle.message("surface.comment")
            ReadingSurface.DISPERSED_COMMENTS -> FocusAideBundle.message("surface.dispersedComments")
            ReadingSurface.STATUS_BAR -> FocusAideBundle.message("surface.status")
            null -> ""
        }
    }
}

private class DispersedDistributionRenderer : DefaultListCellRenderer() {
    override fun getListCellRendererComponent(
        list: JList<*>?,
        value: Any?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus).also {
        text = when (value as? DispersedCommentDistribution) {
            DispersedCommentDistribution.EVEN -> FocusAideBundle.message("settings.dispersedComments.even")
            DispersedCommentDistribution.STABLE_RANDOM ->
                FocusAideBundle.message("settings.dispersedComments.stableRandom")
            null -> ""
        }
    }
}

internal class DataDirectorySettingsUpdater(
    private val settings: FocusAideSettings,
    private val migrate: (Path) -> ReadingOutcome,
    private val confirmUseExisting: (Path) -> Boolean,
    private val useExisting: (Path) -> ReadingOutcome,
) {
    constructor(
        settings: FocusAideSettings,
        migrate: (Path) -> ReadingOutcome,
    ) : this(
        settings = settings,
        migrate = migrate,
        confirmUseExisting = { false },
        useExisting = {
            ReadingOutcome.Rejected("existing-library-cancelled", "The existing library was not selected")
        },
    )

    fun apply(requested: String): Path? {
        val target = try {
            requested.trim().takeIf(String::isNotBlank)?.let { Path.of(it) }
                ?: Path.of(System.getProperty("user.home"), FocusAideSettings.DEFAULT_DIRECTORY_NAME)
        } catch (error: InvalidPathException) {
            throw ConfigurationException(FocusAideBundle.message("settings.migration.invalidPath", error.input))
        }
        if (target.toAbsolutePath().normalize() == settings.resolveDataDirectory().toAbsolutePath().normalize()) {
            return null
        }
        return applyOutcome(migrate(target))
    }

    private fun applyOutcome(outcome: ReadingOutcome): Path? = when (outcome) {
            is ReadingOutcome.DataDirectoryMigrated -> {
                settings.dataDirectory = outcome.activeDirectory.toString()
                outcome.leftoverDirectory
            }
            is ReadingOutcome.DataDirectoryConflict -> {
                if (!confirmUseExisting(outcome.existingDirectory)) {
                    throw ConfigurationException(
                        FocusAideBundle.message("settings.migration.conflict", outcome.existingDirectory),
                    )
                }
                applyOutcome(useExisting(outcome.existingDirectory))
            }
            is ReadingOutcome.Rejected -> throw ConfigurationException(outcome.message)
            else -> throw ConfigurationException(FocusAideBundle.message("settings.migration.failed"))
        }
}
