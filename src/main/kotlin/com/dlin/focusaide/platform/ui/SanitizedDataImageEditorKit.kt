package com.dlin.focusaide.platform.ui

import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.Shape
import kotlin.math.min
import javax.swing.JEditorPane
import javax.swing.text.Element
import javax.swing.text.View
import javax.swing.text.ViewFactory
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.ImageView

/** Installs an HTML renderer that can load only sanitized, embedded raster images. */
internal fun JEditorPane.installSanitizedDataImageEditorKit() {
    if (editorKit !is SanitizedDataImageEditorKit) {
        editorKit = SanitizedDataImageEditorKit()
    }
}

private class SanitizedDataImageEditorKit : HTMLEditorKit() {
    private val sanitizedViewFactory: ViewFactory = SanitizedDataImageViewFactory()

    override fun getViewFactory(): ViewFactory = sanitizedViewFactory
}

private class SanitizedDataImageViewFactory : HTMLEditorKit.HTMLFactory() {
    override fun create(element: Element): View {
        val defaultView = super.create(element)
        return if (defaultView is ImageView) SanitizedDataImageView(element) else defaultView
    }
}

private class SanitizedDataImageView(element: Element) : ImageView(element) {
    private var allocatedWidth = Float.POSITIVE_INFINITY
    private val embeddedUrl: URL? by lazy {
        val source = element.attributes.getAttribute(HTML.Attribute.SRC)?.toString() ?: return@lazy null
        embeddedImageUrl(source)
    }

    override fun getImageURL(): URL? = embeddedUrl

    override fun setSize(width: Float, height: Float) {
        allocatedWidth = width.takeIf { it.isFinite() && it > 0f } ?: Float.POSITIVE_INFINITY
        super.setSize(width, height)
    }

    override fun getPreferredSpan(axis: Int): Float {
        val intrinsicWidth = intrinsicWidth()
        val scale = min(1f, allocatedWidth / intrinsicWidth)
        return when (axis) {
            View.X_AXIS -> intrinsicWidth * scale
            View.Y_AXIS -> intrinsicHeight() * scale
            else -> super.getPreferredSpan(axis)
        }
    }

    override fun getMinimumSpan(axis: Int): Float =
        if (axis == View.X_AXIS) 0f else getPreferredSpan(axis)

    override fun getMaximumSpan(axis: Int): Float = getPreferredSpan(axis)

    private fun intrinsicWidth(): Float =
        image?.getWidth(container)?.takeIf { it > 0 }?.toFloat()
            ?: super.getPreferredSpan(View.X_AXIS).coerceAtLeast(1f)

    private fun intrinsicHeight(): Float =
        image?.getHeight(container)?.takeIf { it > 0 }?.toFloat()
            ?: super.getPreferredSpan(View.Y_AXIS).coerceAtLeast(1f)

    override fun paint(graphics: Graphics, allocation: Shape) {
        val loadedImage = image ?: return super.paint(graphics, allocation)
        val bounds = allocation.bounds
        val intrinsicWidth = loadedImage.getWidth(container).takeIf { it > 0 } ?: return super.paint(graphics, allocation)
        val intrinsicHeight = loadedImage.getHeight(container).takeIf { it > 0 } ?: return super.paint(graphics, allocation)
        val targetWidth = min(bounds.width, intrinsicWidth).coerceAtLeast(1)
        val targetHeight = (intrinsicHeight.toDouble() * targetWidth / intrinsicWidth).toInt().coerceAtLeast(1)
        val target = Rectangle(bounds.x, bounds.y, targetWidth, targetHeight.coerceAtMost(bounds.height))
        graphics.drawImage(
            loadedImage,
            target.x,
            target.y,
            target.width,
            target.height,
            container,
        )
    }
}

private fun embeddedImageUrl(source: String): URL? {
    val separator = source.indexOf(',')
    if (separator <= DATA_URI_PREFIX.length || source.length - separator - 1 > MAX_ENCODED_IMAGE_CHARACTERS) {
        return null
    }
    val descriptor = source.substring(0, separator).lowercase(Locale.ROOT)
    val mediaType = descriptor.removePrefix(DATA_URI_PREFIX).removeSuffix(BASE64_SUFFIX)
    if (
        !descriptor.startsWith(DATA_URI_PREFIX) ||
        !descriptor.endsWith(BASE64_SUFFIX) ||
        mediaType !in SUPPORTED_MEDIA_TYPES
    ) {
        return null
    }
    val bytes = try {
        Base64.getDecoder().decode(source.substring(separator + 1))
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (bytes.isEmpty()) return null

    val identifier = UUID.randomUUID().toString()
    return URL.of(
        URI("focusaide-image", "embedded/$identifier", null),
        EmbeddedImageStreamHandler(bytes, mediaType),
    )
}

private class EmbeddedImageStreamHandler(
    private val bytes: ByteArray,
    private val mediaType: String,
) : URLStreamHandler() {
    override fun openConnection(url: URL): URLConnection = object : URLConnection(url) {
        override fun connect() {
            connected = true
        }

        override fun getInputStream(): ByteArrayInputStream {
            connect()
            return ByteArrayInputStream(bytes)
        }

        override fun getContentType(): String = mediaType

        override fun getContentLength(): Int = bytes.size

        override fun getContentLengthLong(): Long = bytes.size.toLong()
    }
}

private const val DATA_URI_PREFIX = "data:"
private const val BASE64_SUFFIX = ";base64"
private const val MAX_ENCODED_IMAGE_CHARACTERS = 12 * 1024 * 1024
private val SUPPORTED_MEDIA_TYPES = setOf("image/png", "image/jpeg", "image/gif")
