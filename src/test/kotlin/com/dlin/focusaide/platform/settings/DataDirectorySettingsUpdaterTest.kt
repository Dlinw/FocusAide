package com.dlin.focusaide.platform.settings

import com.dlin.focusaide.application.ReadingOutcome
import com.intellij.openapi.options.ConfigurationException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Path

class DataDirectorySettingsUpdaterTest : BasePlatformTestCase() {
    fun testSettingChangesOnlyAfterLibraryMigrationSucceeds() {
        val settings = FocusAideSettings().apply { dataDirectory = "/old" }
        val updater = DataDirectorySettingsUpdater(settings) { target ->
            assertEquals("/old", settings.dataDirectory)
            ReadingOutcome.DataDirectoryMigrated(target, leftoverDirectory = null)
        }

        updater.apply("/new")

        assertEquals("/new", settings.dataDirectory)
    }

    fun testConflictLeavesOriginalSettingUntouched() {
        val settings = FocusAideSettings().apply { dataDirectory = "/old" }
        val updater = DataDirectorySettingsUpdater(settings) {
            ReadingOutcome.DataDirectoryConflict(Path.of("/occupied"))
        }

        try {
            updater.apply("/occupied")
            fail("Expected a configuration error")
        } catch (_: ConfigurationException) {
            // Expected: the existing library must not be overwritten or merged implicitly.
        }
        assertEquals("/old", settings.dataDirectory)
    }

    fun testConfirmedConflictSwitchesToExistingLibraryWithoutRunningMigrationAgain() {
        val settings = FocusAideSettings().apply { dataDirectory = "/old" }
        val occupied = Path.of("/occupied")
        var confirmed: Path? = null
        var selected: Path? = null
        val updater = DataDirectorySettingsUpdater(
            settings = settings,
            migrate = { ReadingOutcome.DataDirectoryConflict(occupied) },
            confirmUseExisting = {
                confirmed = it
                true
            },
            useExisting = {
                selected = it
                ReadingOutcome.DataDirectoryMigrated(it, leftoverDirectory = null)
            },
        )

        updater.apply(occupied.toString())

        assertEquals(occupied, confirmed)
        assertEquals(occupied, selected)
        assertEquals(occupied.toString(), settings.dataDirectory)
    }

    fun testUnchangedDirectoryDoesNotRunMigration() {
        val settings = FocusAideSettings().apply { dataDirectory = "/same" }
        val updater = DataDirectorySettingsUpdater(settings) {
            fail("Migration must not run for the active directory")
            error("unreachable")
        }

        assertNull(updater.apply("/same"))
    }
}
