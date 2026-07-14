package com.dlin.focusaide.platform.settings

import com.dlin.focusaide.domain.ReadingSurface
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Path

class FocusAideSettingsTest : BasePlatformTestCase() {
    fun testBlankDataDirectoryUsesFocusAideDirectoryUnderUserHome() {
        val settings = FocusAideSettings()

        assertEquals(
            Path.of("/home/reader", ".focusaide"),
            settings.resolveDataDirectory(Path.of("/home/reader")),
        )
    }

    fun testExplicitDataDirectoryAndSurfaceArePersistedInState() {
        val settings = FocusAideSettings()

        settings.dataDirectory = "/books/focusaide"
        settings.selectedSurface = ReadingSurface.STATUS_BAR
        settings.autoHideOnDeactivation = false
        settings.toolWindowFontSize = 18
        settings.toolWindowLineSpacingPercent = 165

        assertEquals(Path.of("/books/focusaide"), settings.resolveDataDirectory(Path.of("/ignored")))
        assertEquals(ReadingSurface.STATUS_BAR, settings.selectedSurface)
        assertFalse(settings.autoHideOnDeactivation)
        assertEquals(18, settings.toolWindowFontSize)
        assertEquals(165, settings.toolWindowLineSpacingPercent)
    }
}
