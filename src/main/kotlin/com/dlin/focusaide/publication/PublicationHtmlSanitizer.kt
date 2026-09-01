package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItemId
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

internal data class SanitizedChapter(
    val title: String?,
    val plainText: String,
    val html: SanitizedHtml,
    val anchors: Map<String, Long> = emptyMap(),
)

internal class PublicationHtmlSanitizer(
    private val archive: EpubArchive,
    private val warnings: MutableList<String>,
    private val limits: PublicationImportLimits,
    private val cancellationProbe: CancellationProbe,
    private val spineTargets: Map<String, SpineItemId>,
) {
    private val materializedImages = mutableMapOf<String, String?>()
    private var materializedImageBytes = 0L
    private var materializedImagePixels = 0L
    private var embeddedImageOutputBytes = 0L

    fun sanitize(path: String, bytes: ByteArray): SanitizedChapter {
        cancellationProbe.checkCanceled()
        val document = parse(path, bytes)
        cancellationProbe.checkCanceled()

        preserveSafeStyles(document, path)
        removeActiveContent(document)
        rewriteLinks(document, path)
        cancellationProbe.checkCanceled()
        val clean = Cleaner(SAFE_MARKUP).clean(document)
        clean.outputSettings().prettyPrint(false)
        val extracted = extractPlainText(clean.body())
        val html = "<div class=\"focusaide-publication\">${clean.body().html().trim()}</div>"
        return SanitizedChapter(
            title = chapterTitle(document),
            plainText = extracted.text,
            html = SanitizedHtml(html),
            anchors = extracted.anchors,
        )
    }

    fun extract(path: String, bytes: ByteArray): SanitizedChapter {
        cancellationProbe.checkCanceled()
        val document = parse(path, bytes)
        removeActiveContent(document)
        inspectDeferredResources(document, path)
        document.select("style, link").remove()
        val clean = Cleaner(SAFE_MARKUP).clean(document)
        val extracted = extractPlainText(clean.body())
        return SanitizedChapter(
            title = chapterTitle(document),
            plainText = extracted.text,
            html = SanitizedHtml(""),
            anchors = extracted.anchors,
        )
    }

    private fun parse(path: String, bytes: ByteArray): Document {
        val parser = Parser.htmlParser().setMaxDepth(512)
        return try {
            ByteArrayInputStream(bytes).use { input -> Jsoup.parse(input, null, path, parser) }
        } catch (error: Exception) {
            throw PublicationImportException("invalid-content", "A spine document could not be parsed", error)
        }
    }

    private fun chapterTitle(document: Document): String? = document.title().trim()
        .ifBlank { document.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty() }
        .takeIf { it.isNotBlank() }

    private fun preserveSafeStyles(document: Document, basePath: String) {
        val styles = mutableListOf<String>()
        document.select("style").forEach { style ->
            PublicationCssSanitizer.sanitizeStylesheet(style.data()).takeIf { it.isNotEmpty() }?.let(styles::add)
            style.remove()
        }
        document.select("link[href]").forEach { link ->
            cancellationProbe.checkCanceled()
            val stylesheet = link.attr("rel").split(Regex("\\s+")).any { it.equals("stylesheet", ignoreCase = true) }
            if (stylesheet) {
                when (val resolved = archive.resolve(basePath, link.attr("href"))) {
                    is PublicationReference.Local -> if (archive.contains(resolved.path)) {
                        val css = archive.read(resolved.path, MAX_STYLESHEET_BYTES).toString(StandardCharsets.UTF_8)
                        PublicationCssSanitizer.sanitizeStylesheet(css).takeIf { it.isNotEmpty() }?.let(styles::add)
                    } else {
                        warnings.addOnce("A linked EPUB stylesheet is missing")
                    }
                    is PublicationReference.External,
                    PublicationReference.Blocked,
                    -> warnings.addOnce("Remote or unsafe EPUB stylesheets were removed")
                }
            }
            link.remove()
        }
        document.select("[style]").forEach { element ->
            val safe = PublicationCssSanitizer.sanitizeDeclarations(element.attr("style"))
            if (safe.isEmpty()) element.removeAttr("style") else element.attr("style", safe)
        }
        styles.asReversed().forEach { css ->
            document.body().prependElement("style").appendChild(DataNode(css))
        }
    }

    private fun removeActiveContent(document: Document) {
        val active = document.select("script, iframe, frame, frameset, object, embed, form, input, button, textarea, select, option, audio, video, source")
        if (active.isNotEmpty()) warnings.addOnce("Active or scripted EPUB content was removed")
        active.remove()
        document.select("base, meta[http-equiv], link").remove()
        document.allElements.forEach { element ->
            element.attributes().asList()
                .filter { it.key.startsWith("on", ignoreCase = true) }
                .forEach {
                    element.removeAttr(it.key)
                    warnings.addOnce("Active or scripted EPUB content was removed")
                }
        }
    }

    private fun inspectDeferredResources(document: Document, basePath: String) {
        document.select("link[href]").forEach { link ->
            val stylesheet = link.attr("rel").split(Regex("\\s+")).any { it.equals("stylesheet", ignoreCase = true) }
            if (stylesheet && archive.resolve(basePath, link.attr("href")) !is PublicationReference.Local) {
                warnings.addOnce("Remote or unsafe EPUB stylesheets were removed")
            }
        }
        document.select("a[href]").forEach { link ->
            when (archive.resolve(basePath, link.attr("href"))) {
                is PublicationReference.External -> warnings.addOnce("External links require confirmation before opening")
                PublicationReference.Blocked -> warnings.addOnce("An unsafe link was removed")
                is PublicationReference.Local -> Unit
            }
        }
        document.select("img[src]").forEach { image ->
            if (archive.resolve(basePath, image.attr("src")) !is PublicationReference.Local) {
                warnings.addOnce("Remote images were removed")
            }
        }
    }

    private fun rewriteLinks(document: Document, basePath: String) {
        document.select("a[href]").forEach { link ->
            val original = link.attr("href")
            when (val resolved = archive.resolve(basePath, original)) {
                is PublicationReference.Local -> {
                    val spineTarget = spineTargets[resolved.path]
                    if (archive.contains(resolved.path) && spineTarget != null) {
                        link.attr("href", spineUri(spineTarget, resolved.fragment))
                    } else {
                        link.removeAttr("href")
                        warnings.addOnce("A link outside the EPUB reading order was removed")
                    }
                }
                is PublicationReference.External -> {
                    link.attr("href", externalUri(resolved.value))
                    link.attr("data-focusaide-external-href", resolved.value)
                    warnings.addOnce("External links require confirmation before opening")
                }
                PublicationReference.Blocked -> {
                    link.removeAttr("href")
                    warnings.addOnce("An unsafe link was removed")
                }
            }
        }
        document.select("img[src]").forEach { image ->
            cancellationProbe.checkCanceled()
            when (val resolved = archive.resolve(basePath, image.attr("src"))) {
                is PublicationReference.Local -> {
                    val dataUri = materializeImage(resolved.path)
                    if (dataUri == null) {
                        image.remove()
                        warnings.addOnce("An unavailable or unsafe image was removed")
                    } else if (
                        embeddedImageOutputBytes + dataUri.toByteArray(StandardCharsets.UTF_8).size >
                        limits.maximumEmbeddedImageTotalBytes
                    ) {
                        image.remove()
                        warnings.addOnce("Additional EPUB images were removed after the rendered-image budget was reached")
                    } else {
                        embeddedImageOutputBytes += dataUri.toByteArray(StandardCharsets.UTF_8).size
                        image.attr("src", dataUri)
                    }
                }
                is PublicationReference.External,
                PublicationReference.Blocked,
                -> {
                    image.remove()
                    warnings.addOnce("Remote images were removed")
                }
            }
        }
        document.select("[srcset]").forEach { it.removeAttr("srcset") }
    }

    private fun materializeImage(path: String): String? {
        if (path in materializedImages) return materializedImages[path]
        if (!archive.contains(path)) return null.also { materializedImages[path] = null }
        val bytes = try {
            archive.read(path, limits.maximumEmbeddedImageBytes)
        } catch (error: PublicationImportException) {
            if (error.code == "expanded-size-limit") {
                warnings.addOnce("An oversized EPUB image was removed")
                return null.also { materializedImages[path] = null }
            }
            throw error
        }
        if (materializedImageBytes + bytes.size > limits.maximumEmbeddedImageTotalBytes) {
            warnings.addOnce("Additional EPUB images were removed after the image safety budget was reached")
            return null.also { materializedImages[path] = null }
        }
        val image = SafeRasterImage.inspect(bytes, limits.maximumEmbeddedImagePixels)
        if (image == null) {
            warnings.addOnce("An unsupported or unsafe EPUB image was removed")
            return null.also { materializedImages[path] = null }
        }
        val decodedPixels = image.decodedPixels
        if (decodedPixels > limits.maximumEmbeddedImageTotalPixels - materializedImagePixels) {
            warnings.addOnce("Additional EPUB images were removed after the decoded-image budget was reached")
            return null.also { materializedImages[path] = null }
        }
        materializedImageBytes += bytes.size
        materializedImagePixels += decodedPixels
        val uri = "data:${image.mediaType};base64,${Base64.getEncoder().encodeToString(bytes)}"
        materializedImages[path] = uri
        return uri
    }

    private fun externalUri(value: String): String =
        "focusaide-external://open?url=" + URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun spineUri(spineItemId: SpineItemId, fragment: String?): String {
        val id = URLEncoder.encode(spineItemId.value, StandardCharsets.UTF_8).replace("+", "%20")
        val encodedFragment = fragment
            ?.let { URLEncoder.encode(it, StandardCharsets.UTF_8).replace("+", "%20") }
            .orEmpty()
        return "focusaide-spine://open?id=$id&fragment=$encodedFragment"
    }

    private fun extractPlainText(body: Element): ExtractedText {
        val textBody = body.clone()
        preparePublicationTextBody(textBody)
        val marked = normalizePublicationTextWithMarkers(textBody, "anchor") { markerFor ->
            buildMap {
                textBody.allElements
                    .filter { element ->
                        element.hasAttr("id") ||
                            element.hasAttr("xml:id") ||
                            (element.normalName() == "a" && element.hasAttr("name"))
                    }
                    .forEachIndexed { index, element ->
                        val names = listOf(
                            element.id(),
                            element.attr("xml:id"),
                            element.attr("name").takeIf { element.normalName() == "a" }.orEmpty(),
                        )
                            .map(String::trim)
                            .filter(String::isNotBlank)
                            .distinct()
                        if (names.isNotEmpty()) {
                            put(index, names)
                            element.prependChild(TextNode(markerFor(index)))
                        }
                    }
            }
        }
        val anchors = buildMap {
            marked.normalized.codePointOffsets.forEach { (index, codePointOffset) ->
                marked.metadata[index].orEmpty().forEach { name -> putIfAbsent(name, codePointOffset) }
            }
        }
        return ExtractedText(marked.normalized.text, anchors)
    }

    companion object {
        private val SAFE_MARKUP = Safelist()
            .addTags(
                "a", "abbr", "article", "aside", "b", "blockquote", "br", "caption", "cite", "code",
                "col", "colgroup", "dd", "del", "details", "dfn", "div", "dl", "dt", "em", "figcaption",
                "figure", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "i", "img",
                "ins", "kbd", "li", "main", "mark", "ol", "p", "pre", "q", "rp", "rt", "ruby", "s",
                "samp", "section", "small", "span", "strong", "sub", "summary", "sup", "table", "tbody",
                "td", "tfoot", "th", "thead", "tr", "u", "ul", "var", "style",
            )
            .addAttributes(":all", "class", "dir", "id", "lang", "style", "title", "xml:id")
            .addAttributes("a", "href", "name", "data-focusaide-external-href")
            .addAttributes("col", "span")
            .addAttributes("colgroup", "span")
            .addAttributes("img", "alt", "height", "src", "title", "width")
            .addAttributes("li", "value")
            .addAttributes("ol", "start", "type")
            .addAttributes("td", "colspan", "rowspan")
            .addAttributes("th", "colspan", "rowspan", "scope")
            .addAttributes("ul", "type")
            .addProtocols("a", "href", "#", "focusaide-spine", "focusaide-external")
            .addProtocols("img", "src", "data")
            .preserveRelativeLinks(true)

        private const val MAX_STYLESHEET_BYTES = 1024L * 1024
    }
}

internal fun preparePublicationTextBody(body: Element) {
    body.select("style").remove()
    body.select("br").forEach { it.before(TextNode("\n")) }
    body.select(PUBLICATION_BLOCK_TEXT_ELEMENTS).forEach { block ->
        block.before(TextNode("\n\n"))
        block.after(TextNode("\n\n"))
    }
}

private const val PUBLICATION_BLOCK_TEXT_ELEMENTS =
    "address, article, aside, blockquote, dd, details, div, dl, dt, figcaption, figure, footer, " +
        "h1, h2, h3, h4, h5, h6, header, hr, li, main, ol, p, pre, section, summary, table, tr, ul"

internal fun <T> normalizePublicationTextWithMarkers(
    body: Element,
    markerNamespace: String,
    installMarkers: ((Int) -> String) -> T,
): MarkerNormalizedText<T> {
    val originalText = body.wholeText()
    val markerPrefix = generateSequence { "\uE000${UUID.randomUUID()}:$markerNamespace:" }
        .first { it !in originalText }
    val metadata = installMarkers { index -> "$markerPrefix$index$PUBLICATION_MARKER_SUFFIX" }
    val marked = body.wholeText()
    val withoutMarkers = StringBuilder(marked.length)
    val markerOffsets = mutableMapOf<Int, Int>()
    var consumed = 0
    val markerPattern = Regex("${Regex.escape(markerPrefix)}(\\d+)${Regex.escape(PUBLICATION_MARKER_SUFFIX)}")
    markerPattern.findAll(marked).forEach { match ->
        withoutMarkers.append(marked, consumed, match.range.first)
        markerOffsets[match.groupValues[1].toInt()] = withoutMarkers.length
        consumed = match.range.last + 1
    }
    withoutMarkers.append(marked, consumed, marked.length)
    return MarkerNormalizedText(normalizePlainText(withoutMarkers.toString(), markerOffsets), metadata)
}

internal data class MarkerNormalizedText<T>(
    val normalized: NormalizedPlainText,
    val metadata: T,
)

private const val PUBLICATION_MARKER_SUFFIX = "\uE001"

internal fun normalizePlainText(
    raw: String,
    rawOffsets: Map<Int, Int>,
): NormalizedPlainText {
    var text = raw.replace('\u00A0', ' ')
    val offsets = rawOffsets.toMutableMap()

    fun apply(transformation: MappedText) {
        offsets.clear()
        offsets.putAll(transformation.mappedOffsets)
        text = transformation.text
    }

    apply(collapseHorizontalWhitespace(text, offsets))
    apply(removeSpacesAroundNewlines(text, offsets))
    apply(collapseExcessNewlines(text, offsets))

    val leading = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: text.length
    val trailingExclusive = text.indexOfLast { !it.isWhitespace() }
        .let { if (it < 0) leading else it + 1 }
    val trimmed = text.substring(leading, trailingExclusive)
    return NormalizedPlainText(
        text = trimmed,
        codePointOffsets = offsets.mapValues { (_, offset) ->
            val trimmedOffset = offset.coerceIn(leading, trailingExclusive) - leading
            trimmed.codePointCount(0, trimmedOffset).toLong()
        },
    )
}

private fun collapseHorizontalWhitespace(input: String, offsets: Map<Int, Int>): MappedText {
    val output = StringBuilder(input.length)
    val recorder = BoundaryOffsetRecorder(offsets).apply { record(0, 0) }
    var inWhitespace = false
    input.forEachIndexed { index, character ->
        if (character == ' ' || character == '\t' || character == '\u000B' || character == '\u000C') {
            if (!inWhitespace) output.append(' ')
            inWhitespace = true
        } else {
            output.append(character)
            inWhitespace = false
        }
        recorder.record(index + 1, output.length)
    }
    return MappedText(output.toString(), recorder.result())
}

private fun removeSpacesAroundNewlines(input: String, offsets: Map<Int, Int>): MappedText {
    val output = StringBuilder(input.length)
    val recorder = BoundaryOffsetRecorder(offsets).apply { record(0, 0) }
    var index = 0
    while (index < input.length) {
        when (input[index]) {
            ' ' -> {
                var spaceEnd = index
                while (spaceEnd < input.length && input[spaceEnd] == ' ') spaceEnd += 1
                if (spaceEnd < input.length && input[spaceEnd] == '\n') {
                    for (boundary in index + 1..spaceEnd) recorder.record(boundary, output.length)
                    output.append('\n')
                    recorder.record(spaceEnd + 1, output.length)
                    index = spaceEnd + 1
                    while (index < input.length && input[index] == ' ') {
                        index += 1
                        recorder.record(index, output.length)
                    }
                } else {
                    while (index < spaceEnd) {
                        output.append(' ')
                        index += 1
                        recorder.record(index, output.length)
                    }
                }
            }
            '\n' -> {
                output.append('\n')
                index += 1
                recorder.record(index, output.length)
                while (index < input.length && input[index] == ' ') {
                    index += 1
                    recorder.record(index, output.length)
                }
            }
            else -> {
                output.append(input[index])
                index += 1
                recorder.record(index, output.length)
            }
        }
    }
    return MappedText(output.toString(), recorder.result())
}

private fun collapseExcessNewlines(input: String, offsets: Map<Int, Int>): MappedText {
    val output = StringBuilder(input.length)
    val recorder = BoundaryOffsetRecorder(offsets).apply { record(0, 0) }
    var index = 0
    while (index < input.length) {
        if (input[index] != '\n') {
            output.append(input[index])
            index += 1
            recorder.record(index, output.length)
            continue
        }
        var runEnd = index
        while (runEnd < input.length && input[runEnd] == '\n') runEnd += 1
        val outputStart = output.length
        repeat(minOf(2, runEnd - index)) { output.append('\n') }
        for (consumed in 1..runEnd - index) {
            recorder.record(index + consumed, outputStart + minOf(2, consumed))
        }
        index = runEnd
    }
    return MappedText(output.toString(), recorder.result())
}

private data class ExtractedText(
    val text: String,
    val anchors: Map<String, Long>,
)

internal data class NormalizedPlainText(
    val text: String,
    val codePointOffsets: Map<Int, Long>,
)

private data class MappedText(
    val text: String,
    val mappedOffsets: Map<Int, Int>,
)

private class BoundaryOffsetRecorder(offsets: Map<Int, Int>) {
    private val pending = offsets.entries.sortedBy { it.value }
    private val mapped = mutableMapOf<Int, Int>()
    private var next = 0

    fun record(inputBoundary: Int, outputBoundary: Int) {
        while (next < pending.size && pending[next].value == inputBoundary) {
            mapped[pending[next].key] = outputBoundary
            next += 1
        }
    }

    fun result(): Map<Int, Int> {
        check(next == pending.size) { "A publication text offset was outside the normalized input" }
        return mapped
    }
}

private data class SafeRasterImage(
    val mediaType: String,
    val width: Int,
    val height: Int,
    val decodedPixels: Long = width.toLong() * height,
) {
    companion object {
        fun inspect(bytes: ByteArray, maximumPixels: Long): SafeRasterImage? {
            val image = inspectPng(bytes) ?: inspectGif(bytes, maximumPixels) ?: inspectJpeg(bytes) ?: return null
            if (image.width <= 0 || image.height <= 0) return null
            if (image.width > MAX_DIMENSION || image.height > MAX_DIMENSION) return null
            if (image.decodedPixels > maximumPixels) return null
            return image
        }

        private fun inspectPng(bytes: ByteArray): SafeRasterImage? {
            if (bytes.size < MINIMUM_PNG_BYTES || !bytes.startsWith(PNG_SIGNATURE)) return null
            var index = PNG_SIGNATURE.size
            var image: SafeRasterImage? = null
            var sawImageData = false
            while (index + PNG_CHUNK_OVERHEAD <= bytes.size) {
                val chunkLength = bytes.readUnsignedIntBigEndian(index)
                val chunkEnd = index.toLong() + PNG_CHUNK_OVERHEAD + chunkLength
                if (chunkEnd > bytes.size || chunkEnd > Int.MAX_VALUE) return null
                val typeOffset = index + 4
                val dataOffset = index + 8
                when {
                    index == PNG_SIGNATURE.size -> {
                        if (chunkLength != PNG_IHDR_DATA_BYTES || !bytes.matchesAscii(typeOffset, "IHDR")) return null
                        val bitDepth = bytes[dataOffset + 8].toInt() and 0xFF
                        val colorType = bytes[dataOffset + 9].toInt() and 0xFF
                        val compression = bytes[dataOffset + 10].toInt() and 0xFF
                        val filter = bytes[dataOffset + 11].toInt() and 0xFF
                        val interlace = bytes[dataOffset + 12].toInt() and 0xFF
                        if (
                            !validPngBitDepth(bitDepth, colorType) ||
                            compression != 0 ||
                            filter != 0 ||
                            interlace !in 0..1
                        ) {
                            return null
                        }
                        image = SafeRasterImage(
                            "image/png",
                            bytes.readIntBigEndian(dataOffset),
                            bytes.readIntBigEndian(dataOffset + 4),
                        )
                    }
                    bytes.matchesAscii(typeOffset, "IHDR") -> return null
                    bytes.matchesAscii(typeOffset, "acTL") ||
                        bytes.matchesAscii(typeOffset, "fcTL") ||
                        bytes.matchesAscii(typeOffset, "fdAT") -> return null
                    bytes.matchesAscii(typeOffset, "IDAT") -> sawImageData = true
                    bytes.matchesAscii(typeOffset, "IEND") -> {
                        if (chunkLength != 0L || !sawImageData) return null
                        return image
                    }
                }
                index = chunkEnd.toInt()
            }
            return null
        }

        private fun inspectGif(bytes: ByteArray, maximumPixels: Long): SafeRasterImage? {
            if (bytes.size < MINIMUM_GIF_BYTES || (!bytes.startsWith(GIF_87A) && !bytes.startsWith(GIF_89A))) return null
            val canvasWidth = bytes.readUnsignedShortLittleEndian(6)
            val canvasHeight = bytes.readUnsignedShortLittleEndian(8)
            if (!validRasterDimensions(canvasWidth, canvasHeight, maximumPixels)) return null

            var index = GIF_HEADER_AND_SCREEN_BYTES
            val screenPacked = bytes[10].toInt() and 0xFF
            if (screenPacked and GIF_COLOR_TABLE_FLAG != 0) {
                index = skipGifColorTable(index, screenPacked, bytes.size) ?: return null
            }
            var frames = 0
            while (index < bytes.size) {
                when (bytes[index].toInt() and 0xFF) {
                    GIF_TRAILER -> return if (frames >= 1) {
                        SafeRasterImage(
                            "image/gif",
                            canvasWidth,
                            canvasHeight,
                            decodedPixels = canvasWidth.toLong() * canvasHeight * frames,
                        )
                    } else {
                        null
                    }
                    GIF_EXTENSION -> {
                        if (index + 2 > bytes.size) return null
                        index = skipGifSubBlocks(bytes, index + 2) ?: return null
                    }
                    GIF_IMAGE_DESCRIPTOR -> {
                        if (index + GIF_IMAGE_DESCRIPTOR_BYTES > bytes.size) return null
                        val left = bytes.readUnsignedShortLittleEndian(index + 1)
                        val top = bytes.readUnsignedShortLittleEndian(index + 3)
                        val width = bytes.readUnsignedShortLittleEndian(index + 5)
                        val height = bytes.readUnsignedShortLittleEndian(index + 7)
                        if (
                            !validRasterDimensions(width, height, maximumPixels) ||
                            left + width > canvasWidth ||
                            top + height > canvasHeight
                        ) {
                            return null
                        }
                        frames += 1
                        if (
                            frames > MAXIMUM_GIF_FRAMES ||
                            canvasWidth.toLong() * canvasHeight * frames > maximumPixels
                        ) {
                            return null
                        }
                        val imagePacked = bytes[index + 9].toInt() and 0xFF
                        index += GIF_IMAGE_DESCRIPTOR_BYTES
                        if (imagePacked and GIF_COLOR_TABLE_FLAG != 0) {
                            index = skipGifColorTable(index, imagePacked, bytes.size) ?: return null
                        }
                        if (index >= bytes.size || (bytes[index].toInt() and 0xFF) !in 2..8) return null
                        index = skipGifSubBlocks(bytes, index + 1) ?: return null
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun validPngBitDepth(bitDepth: Int, colorType: Int): Boolean = when (colorType) {
            0 -> bitDepth in setOf(1, 2, 4, 8, 16)
            2, 4, 6 -> bitDepth in setOf(8, 16)
            3 -> bitDepth in setOf(1, 2, 4, 8)
            else -> false
        }

        private fun validRasterDimensions(width: Int, height: Int, maximumPixels: Long): Boolean =
            width > 0 &&
                height > 0 &&
                width <= MAX_DIMENSION &&
                height <= MAX_DIMENSION &&
                width.toLong() * height <= maximumPixels

        private fun skipGifColorTable(index: Int, packed: Int, maximum: Int): Int? {
            val entries = 1 shl ((packed and GIF_COLOR_TABLE_SIZE_MASK) + 1)
            val end = index + entries * 3
            return end.takeIf { it <= maximum }
        }

        private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int? {
            var index = start
            while (index < bytes.size) {
                val length = bytes[index].toInt() and 0xFF
                index += 1
                if (length == 0) return index
                if (index + length > bytes.size) return null
                index += length
            }
            return null
        }

        private fun inspectJpeg(bytes: ByteArray): SafeRasterImage? {
            if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
            var index = 2
            while (index + 8 < bytes.size) {
                if (bytes[index] != 0xFF.toByte()) {
                    index += 1
                    continue
                }
                while (index < bytes.size && bytes[index] == 0xFF.toByte()) index += 1
                if (index >= bytes.size) return null
                val marker = bytes[index].toInt() and 0xFF
                index += 1
                if (marker == 0xD9 || marker == 0xDA) return null
                if (marker == 0x01 || marker in 0xD0..0xD8) continue
                if (index + 1 >= bytes.size) return null
                val segmentLength = bytes.readUnsignedShortBigEndian(index)
                if (segmentLength < 2 || index + segmentLength > bytes.size) return null
                if (marker in JPEG_START_OF_FRAME_MARKERS && segmentLength >= 7) {
                    val height = bytes.readUnsignedShortBigEndian(index + 3)
                    val width = bytes.readUnsignedShortBigEndian(index + 5)
                    return SafeRasterImage("image/jpeg", width, height)
                }
                index += segmentLength
            }
            return null
        }

private const val MAX_DIMENSION = 16_384
private const val MAXIMUM_GIF_FRAMES = 200
        private const val MINIMUM_PNG_BYTES = 33
        private const val PNG_CHUNK_OVERHEAD = 12
        private const val PNG_IHDR_DATA_BYTES = 13L
        private const val MINIMUM_GIF_BYTES = 14
        private const val GIF_HEADER_AND_SCREEN_BYTES = 13
        private const val GIF_IMAGE_DESCRIPTOR_BYTES = 10
        private const val GIF_COLOR_TABLE_FLAG = 0x80
        private const val GIF_COLOR_TABLE_SIZE_MASK = 0x07
        private const val GIF_EXTENSION = 0x21
        private const val GIF_IMAGE_DESCRIPTOR = 0x2C
        private const val GIF_TRAILER = 0x3B
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )
        private val GIF_87A = "GIF87a".toByteArray(StandardCharsets.US_ASCII)
        private val GIF_89A = "GIF89a".toByteArray(StandardCharsets.US_ASCII)
        private val JPEG_START_OF_FRAME_MARKERS = setOf(
            0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
            0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
        )
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.readIntBigEndian(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 24) or
        ((this[offset + 1].toInt() and 0xFF) shl 16) or
        ((this[offset + 2].toInt() and 0xFF) shl 8) or
        (this[offset + 3].toInt() and 0xFF)

private fun ByteArray.readUnsignedIntBigEndian(offset: Int): Long = readIntBigEndian(offset).toLong() and 0xFFFF_FFFFL

private fun ByteArray.matchesAscii(offset: Int, expected: String): Boolean =
    offset >= 0 &&
        offset + expected.length <= size &&
        expected.indices.all { index -> this[offset + index] == expected[index].code.toByte() }

private fun ByteArray.readUnsignedShortBigEndian(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)

private fun ByteArray.readUnsignedShortLittleEndian(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

internal fun MutableList<String>.addOnce(warning: String) {
    if (warning !in this) add(warning)
}
