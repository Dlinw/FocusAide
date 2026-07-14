package com.dlin.focusaide.platform.ui.status

import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import javax.swing.JComponent

class FocusAideStatusBarWidget : CustomStatusBarWidget {
    internal val component: JBLabel by lazy(LazyThreadSafetyMode.NONE) {
        JBLabel().apply {
            border = JBUI.Borders.empty(0, 6)
            isVisible = false
        }
    }

    override fun ID(): String = ID

    override fun getComponent(): JComponent = component

    fun showText(text: String) {
        UIUtil.invokeLaterIfNeeded {
            component.text = text.replace(Regex("\\s+"), " ").trim().limitCodePoints(72)
            component.isVisible = component.text.isNotEmpty()
        }
    }

    fun clear() {
        UIUtil.invokeLaterIfNeeded {
            component.text = ""
            component.isVisible = false
        }
    }

    override fun dispose() {
        clear()
    }

    companion object {
        const val ID = "FocusAide.Status"
    }
}

private fun String.limitCodePoints(maximum: Int): String {
    val count = codePointCount(0, length)
    if (count <= maximum) return this
    val end = offsetByCodePoints(0, (maximum - 3).coerceAtLeast(0))
    return substring(0, end).trimEnd() + "..."
}

class FocusAideStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = FocusAideStatusBarWidget.ID

    override fun getDisplayName(): String = FocusAideBundle.message("surface.status")

    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget =
        FocusAideStatusBarWidget().also { widget ->
            service<SurfaceCoordinator>().registerStatusWidget(project, widget)
        }

    override fun disposeWidget(widget: StatusBarWidget) {
        service<SurfaceCoordinator>().unregisterStatusWidget(widget)
        super.disposeWidget(widget)
    }

    override fun isConfigurable(): Boolean = false
}
