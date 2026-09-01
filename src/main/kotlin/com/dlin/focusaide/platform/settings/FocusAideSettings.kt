package com.dlin.focusaide.platform.settings

import com.dlin.focusaide.domain.ReadingSurface
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.nio.file.Path

enum class DispersedCommentDistribution {
    EVEN,
    STABLE_RANDOM,
}

@Service(Service.Level.APP)
@State(
    name = "FocusAideSettings",
    storages = [Storage(value = "FocusAide.xml", roamingType = RoamingType.DISABLED)],
)
class FocusAideSettings : SerializablePersistentStateComponent<FocusAideSettings.SettingsState>(SettingsState()) {
    data class SettingsState(
        val dataDirectory: String = "",
        val selectedSurface: String = ReadingSurface.DOCUMENTATION_POPUP.name,
        val autoHideOnDeactivation: Boolean = true,
        val toolWindowFontSize: Int = 0,
        val toolWindowLineSpacingPercent: Int = 150,
        val dispersedCommentDensityPercent: Int = 70,
        val dispersedCommentDistribution: String = DispersedCommentDistribution.EVEN.name,
    )

    var dataDirectory: String
        get() = state.dataDirectory
        set(value) {
            updateState { it.copy(dataDirectory = value.trim()) }
        }

    var selectedSurface: ReadingSurface
        get() = runCatching { ReadingSurface.valueOf(state.selectedSurface) }
            .getOrDefault(ReadingSurface.DOCUMENTATION_POPUP)
        set(value) {
            updateState { it.copy(selectedSurface = value.name) }
        }

    var autoHideOnDeactivation: Boolean
        get() = state.autoHideOnDeactivation
        set(value) {
            updateState { it.copy(autoHideOnDeactivation = value) }
        }

    var toolWindowFontSize: Int
        get() = state.toolWindowFontSize
        set(value) {
            require(value == 0 || value in 8..36)
            updateState { it.copy(toolWindowFontSize = value) }
        }

    var toolWindowLineSpacingPercent: Int
        get() = state.toolWindowLineSpacingPercent
        set(value) {
            require(value in 100..250)
            updateState { it.copy(toolWindowLineSpacingPercent = value) }
        }

    var dispersedCommentDensityPercent: Int
        get() = state.dispersedCommentDensityPercent
        set(value) {
            require(value in 10..100 && value % 5 == 0)
            updateState { it.copy(dispersedCommentDensityPercent = value) }
        }

    var dispersedCommentDistribution: DispersedCommentDistribution
        get() = runCatching { DispersedCommentDistribution.valueOf(state.dispersedCommentDistribution) }
            .getOrDefault(DispersedCommentDistribution.EVEN)
        set(value) {
            updateState { it.copy(dispersedCommentDistribution = value.name) }
        }

    fun resolveDataDirectory(userHome: Path = Path.of(System.getProperty("user.home"))): Path =
        dataDirectory.takeIf(String::isNotBlank)?.let { Path.of(it) }
            ?: userHome.resolve(DEFAULT_DIRECTORY_NAME)

    companion object {
        const val DEFAULT_DIRECTORY_NAME = ".focusaide"
    }
}
