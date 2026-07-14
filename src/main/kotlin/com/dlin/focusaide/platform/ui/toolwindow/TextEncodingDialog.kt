package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.publication.TextEncodingPreview
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

internal class TextEncodingDialog(
    project: Project,
    sourceFileName: String,
    private val preview: TextEncodingPreview,
) : DialogWrapper(project) {
    private val encodings = ComboBox(preview.candidates.map { it.encoding }.toTypedArray())
    private val sample = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(8)
    }

    val selectedEncoding: String
        get() = encodings.selectedItem as String

    init {
        title = FocusAideBundle.message("textEncoding.title", sourceFileName)
        encodings.selectedItem = preview.detectedEncoding
        encodings.addActionListener { refreshSample() }
        refreshSample()
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(8))).apply {
        border = JBUI.Borders.empty(8)
        add(
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                add(JBLabel(FocusAideBundle.message("textEncoding.encoding")), BorderLayout.WEST)
                add(encodings, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(sample), BorderLayout.CENTER)
        preferredSize = Dimension(JBUI.scale(620), JBUI.scale(360))
    }

    private fun refreshSample() {
        sample.text = preview.candidates
            .firstOrNull { it.encoding == encodings.selectedItem }
            ?.sample
            .orEmpty()
        sample.caretPosition = 0
    }
}
