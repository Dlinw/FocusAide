package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.domain.PublicationContent
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.ImageIcon
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.max
import kotlin.math.min

internal class DispersedImagePreview(
    private val editor: Editor,
) : Disposable {
    private val disposed = AtomicBoolean()
    private var imagePopup: JBPopup? = null
    private var popupImage: PublicationContent.Image? = null
    private var pendingImage: PublicationContent.Image? = null
    private var lastImagePoint = Point()
    private val hoverTimer = Timer(HOVER_DELAY_MILLIS) { pendingImage?.let { open(it, lastImagePoint) } }
        .apply { isRepeats = false }
    private val closeTimer = Timer(CLOSE_DELAY_MILLIS) { close() }.apply { isRepeats = false }

    fun hover(image: PublicationContent.Image, point: Point) {
        if (disposed.get()) return
        closeTimer.stop()
        lastImagePoint = point
        if (imagePopup != null && popupImage == image) return
        if (pendingImage == image && hoverTimer.isRunning) return
        pendingImage = image
        hoverTimer.restart()
    }

    fun open(image: PublicationContent.Image, point: Point) {
        if (disposed.get()) return
        hoverTimer.stop()
        pendingImage = null
        if (imagePopup != null && popupImage == image) return
        close()
        val bytes = decodeDataImage(image.dataUri) ?: return
        val icon = ImageIcon(bytes)
        if (icon.iconWidth <= 0 || icon.iconHeight <= 0) return
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        val maximumSize = Dimension(
            min(JBUI.scale(900), (screen.width * 0.75).toInt()),
            min(JBUI.scale(700), (screen.height * 0.75).toInt()),
        )
        val imagePanel = ZoomableImagePanel(icon, maximumSize)
        val scrollPane = JBScrollPane(imagePanel).apply {
            preferredSize = Dimension(
                min(maximumSize.width, max(JBUI.scale(180), imagePanel.preferredSize.width + JBUI.scale(8))),
                min(maximumSize.height, max(JBUI.scale(120), imagePanel.preferredSize.height + JBUI.scale(8))),
            )
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            border = JBUI.Borders.empty()
        }
        imagePanel.installViewport(scrollPane.viewport)
        val keepOpen = object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) {
                closeTimer.stop()
            }

            override fun mouseExited(event: MouseEvent) {
                scheduleClose()
            }
        }
        imagePanel.addMouseListener(keepOpen)
        scrollPane.addMouseListener(keepOpen)
        scrollPane.viewport.addMouseListener(keepOpen)
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scrollPane, imagePanel)
            .setProject(editor.project)
            .setFocusable(false)
            .setRequestFocus(false)
            .setCancelKeyEnabled(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .setResizable(true)
            .setMovable(true)
            .createPopup()
        popup.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                if (imagePopup === popup) {
                    imagePopup = null
                    popupImage = null
                }
            }
        })
        imagePopup = popup
        popupImage = image
        popup.show(RelativePoint(editor.contentComponent, point))
    }

    fun scheduleClose() {
        if (disposed.get()) return
        hoverTimer.stop()
        pendingImage = null
        if (!closeTimer.isRunning) closeTimer.start()
    }

    fun close() {
        closeTimer.stop()
        val popup = imagePopup
        imagePopup = null
        popupImage = null
        if (popup != null && !popup.isDisposed) popup.cancel()
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        hoverTimer.stop()
        closeTimer.stop()
        close()
    }
}

private class ZoomableImagePanel(
    private val icon: ImageIcon,
    private val fitBounds: Dimension,
) : JPanel() {
    private var scale = min(1.0, min(fitBounds.width.toDouble() / icon.iconWidth, fitBounds.height.toDouble() / icon.iconHeight))
    private var viewport: javax.swing.JViewport? = null
    private var dragOrigin: Point? = null
    private var viewOrigin: Point? = null

    init {
        isOpaque = true
        background = Color(30, 30, 30)
        updatePreferredSize()
        val mouse = object : MouseAdapter() {
            override fun mouseWheelMoved(event: MouseWheelEvent) {
                zoomAt(event.point, if (event.wheelRotation < 0) 1.1 else 1.0 / 1.1)
                event.consume()
            }

            override fun mousePressed(event: MouseEvent) {
                dragOrigin = event.point
                viewOrigin = viewport?.viewPosition
            }

            override fun mouseDragged(event: MouseEvent) {
                val start = dragOrigin ?: return
                val origin = viewOrigin ?: return
                setViewPosition(Point(origin.x - (event.x - start.x), origin.y - (event.y - start.y)))
            }

            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2) fitToWindow()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
    }

    fun installViewport(viewport: javax.swing.JViewport) {
        this.viewport = viewport
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val copy = graphics.create() as Graphics2D
        try {
            copy.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            copy.drawImage(icon.image, 0, 0, preferredSize.width, preferredSize.height, this)
        } finally {
            copy.dispose()
        }
    }

    private fun zoomAt(point: Point, factor: Double) {
        val oldScale = scale
        val newScale = (scale * factor).coerceIn(MINIMUM_IMAGE_SCALE, MAXIMUM_IMAGE_SCALE)
        if (newScale == oldScale) return
        val view = viewport
        val relative = view?.viewPosition?.let { Point(point.x - it.x, point.y - it.y) } ?: point
        val imageX = point.x / oldScale
        val imageY = point.y / oldScale
        scale = newScale
        updatePreferredSize()
        revalidate()
        repaint()
        SwingUtilities.invokeLater {
            setViewPosition(Point((imageX * scale).toInt() - relative.x, (imageY * scale).toInt() - relative.y))
        }
    }

    private fun fitToWindow() {
        scale = min(1.0, min(fitBounds.width.toDouble() / icon.iconWidth, fitBounds.height.toDouble() / icon.iconHeight))
        updatePreferredSize()
        revalidate()
        repaint()
        SwingUtilities.invokeLater { setViewPosition(Point()) }
    }

    private fun setViewPosition(point: Point) {
        val view = viewport ?: return
        val maximumX = max(0, preferredSize.width - view.extentSize.width)
        val maximumY = max(0, preferredSize.height - view.extentSize.height)
        view.viewPosition = Point(point.x.coerceIn(0, maximumX), point.y.coerceIn(0, maximumY))
    }

    private fun updatePreferredSize() {
        preferredSize = Dimension(
            max(1, (icon.iconWidth * scale).toInt()),
            max(1, (icon.iconHeight * scale).toInt()),
        )
    }
}

private fun decodeDataImage(dataUri: String): ByteArray? {
    val comma = dataUri.indexOf(',')
    if (comma <= 0 || !dataUri.substring(0, comma).endsWith(";base64", ignoreCase = true)) return null
    return runCatching { Base64.getDecoder().decode(dataUri.substring(comma + 1)) }.getOrNull()
}

private const val HOVER_DELAY_MILLIS = 300
private const val CLOSE_DELAY_MILLIS = 300
private const val MINIMUM_IMAGE_SCALE = 0.1
private const val MAXIMUM_IMAGE_SCALE = 8.0
