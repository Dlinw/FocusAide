package com.dlin.focusaide.platform.ui

import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Base64
import java.util.Locale
import java.util.UUID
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
    private val embeddedUrl: URL? by lazy {
        val source = element.attributes.getAttribute(HTML.Attribute.SRC)?.toString() ?: return@lazy null
        embeddedImageUrl(source)
    }

    override fun getImageURL(): URL? = embeddedUrl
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
