package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.PublicationContent
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.SpineItem
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode

/** Reconstructs the sanitized text/image reading order without exposing archive resources. */
internal object PublicationContentExtractor {
    fun extract(item: SpineItem, sanitizedHtml: String): List<PublicationContent> {
        if (sanitizedHtml.isBlank()) return emptyList()
        val document = Jsoup.parseBodyFragment(sanitizedHtml)
        val body = document.body().clone()
        preparePublicationTextBody(body)
        val marked = normalizePublicationTextWithMarkers(body, "image") { markerFor ->
            body.select("img[src]")
                .filter { it.attr("src").startsWith("data:", ignoreCase = true) }
                .mapIndexed { index, image ->
                    val description = image.attr("alt").trim()
                        .ifBlank { image.attr("title").trim() }
                        .takeIf(String::isNotBlank)
                    ImageRecord(index, image.attr("src"), description)
                        .also { image.before(TextNode(markerFor(index))) }
                }
            }
        val images = marked.metadata
        if (images.isEmpty()) return emptyList()

        val canonical = item.plainText
        val imageOffsets = images.mapNotNull { image ->
            marked.normalized.codePointOffsets[image.index]
                ?.coerceIn(0, canonical.codePointCount(0, canonical.length).toLong())
                ?.let { offset -> image.copy(normalizedOffset = offset) }
        }
        if (imageOffsets.isEmpty()) return emptyList()
        return mergeTextAndImages(item, imageOffsets)
    }

    private fun mergeTextAndImages(
        item: SpineItem,
        images: List<ImageRecord>,
    ): List<PublicationContent> {
        val result = mutableListOf<PublicationContent>()
        val groupedImages = images.groupBy(ImageRecord::normalizedOffset).toSortedMap()
        val textLength = item.plainText.codePointCount(0, item.plainText.length).toLong()
        val boundaries = (listOf(0L, textLength) + groupedImages.keys).distinct().sorted()
        var paragraphIndex = 0

        boundaries.forEachIndexed { index, boundary ->
            groupedImages[boundary].orEmpty().forEachIndexed { ordinal, image ->
                result += PublicationContent.Image(
                    startInclusive = ReadingLocator(item.id, boundary, contentOrdinal = ordinal),
                    endExclusive = ReadingLocator(item.id, boundary, contentOrdinal = ordinal + 1),
                    dataUri = image.dataUri,
                    description = image.description,
                )
            }
            val nextBoundary = boundaries.getOrNull(index + 1) ?: return@forEachIndexed
            if (nextBoundary <= boundary) return@forEachIndexed
            val startChar = item.plainText.offsetByCodePoints(0, boundary.toInt())
            val endChar = item.plainText.offsetByCodePoints(0, nextBoundary.toInt())
            val region = item.plainText.substring(startChar, endChar)
            val leadingOrdinal = groupedImages[boundary].orEmpty().size
            var regionChar = 0
            Regex("\\n{2,}").findAll(region).forEach { separator ->
                paragraphIndex = addTextRegion(
                    item = item,
                    region = region,
                    fromChar = regionChar,
                    toChar = separator.range.first,
                    baseOffset = boundary,
                    initialOrdinal = if (regionChar == 0) leadingOrdinal else 0,
                    paragraphIndex = paragraphIndex,
                    result = result,
                )
                regionChar = separator.range.last + 1
            }
            paragraphIndex = addTextRegion(
                item = item,
                region = region,
                fromChar = regionChar,
                toChar = region.length,
                baseOffset = boundary,
                initialOrdinal = if (regionChar == 0) leadingOrdinal else 0,
                paragraphIndex = paragraphIndex,
                result = result,
            )
        }
        return result.sortedWith(
            compareBy<PublicationContent>({ it.startInclusive.normalizedCodePointOffset }, { it.startInclusive.contentOrdinal }),
        )
    }

    private fun addTextRegion(
        item: SpineItem,
        region: String,
        fromChar: Int,
        toChar: Int,
        baseOffset: Long,
        initialOrdinal: Int,
        paragraphIndex: Int,
        result: MutableList<PublicationContent>,
    ): Int {
        if (toChar <= fromChar) return paragraphIndex
        val raw = region.substring(fromChar, toChar)
        val leadingChars = raw.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: return paragraphIndex
        val trailingExclusive = raw.indexOfLast { !it.isWhitespace() } + 1
        val text = raw.substring(leadingChars, trailingExclusive)
        val before = region.substring(0, fromChar + leadingChars).codePointCount(0, fromChar + leadingChars)
        val startOffset = baseOffset + before
        val endOffset = startOffset + text.codePointCount(0, text.length)
        result += PublicationContent.Text(
            startInclusive = ReadingLocator(item.id, startOffset, contentOrdinal = initialOrdinal),
            endExclusive = ReadingLocator(item.id, endOffset),
            text = text,
            paragraphIndex = paragraphIndex,
        )
        return paragraphIndex + 1
    }

    private data class ImageRecord(
        val index: Int,
        val dataUri: String,
        val description: String?,
        val normalizedOffset: Long = 0,
    )
}
