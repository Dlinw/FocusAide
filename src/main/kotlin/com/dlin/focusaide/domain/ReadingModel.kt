package com.dlin.focusaide.domain

import java.nio.file.Path

fun interface CancellationProbe {
    fun checkCanceled()

    companion object {
        val NONE: CancellationProbe = CancellationProbe {}
    }
}

@JvmInline
value class BookId(val value: String) {
    init {
        require(value.isNotBlank()) { "Book ID must not be blank" }
    }
}

@JvmInline
value class SpineItemId(val value: String) {
    init {
        require(value.isNotBlank()) { "Spine item ID must not be blank" }
    }
}

@JvmInline
value class SanitizedHtml(val value: String)

enum class BookFormat {
    EPUB,
    TXT,
}

data class Book(
    val id: BookId,
    val title: String,
    val author: String?,
    val format: BookFormat,
    val contentHash: String,
    val sourceFileName: String,
    val managedFile: Path,
    val warnings: List<String> = emptyList(),
)

data class SpineItem(
    val id: SpineItemId,
    val title: String?,
    val plainText: String,
    val sanitizedHtml: SanitizedHtml,
    val sourcePath: String? = null,
    val anchors: Map<String, Long> = emptyMap(),
)

data class TocEntry(
    val title: String,
    val spineItemId: SpineItemId,
    val children: List<TocEntry> = emptyList(),
    val normalizedCodePointOffset: Long = 0,
)

data class BookDocument(
    val bookId: BookId,
    val title: String,
    val author: String?,
    val format: BookFormat,
    val spine: List<SpineItem>,
    val tableOfContents: List<TocEntry> = emptyList(),
    private val richHtmlLoader: ((SpineItem) -> SanitizedHtml?)? = null,
    private val structuredContentLoader: ((SpineItem) -> List<PublicationContent>)? = null,
) {
    private val structuredContentCache = mutableMapOf<SpineItemId, List<PublicationContent>>()

    init {
        require(spine.isNotEmpty()) { "A book document must have a readable spine" }
        require(spine.map { it.id }.toSet().size == spine.size) { "Spine item IDs must be unique" }
    }

    fun spineIndex(id: SpineItemId): Int = spine.indexOfFirst { it.id == id }

    fun richHtml(id: SpineItemId): SanitizedHtml? {
        val item = spine.getOrNull(spineIndex(id)) ?: return null
        return item.sanitizedHtml.takeIf { it.value.isNotBlank() } ?: richHtmlLoader?.invoke(item)
    }

    fun structuredContent(id: SpineItemId): List<PublicationContent> {
        val item = spine.getOrNull(spineIndex(id)) ?: return emptyList()
        return structuredContentCache.getOrPut(id) {
            structuredContentLoader?.invoke(item)
                ?.takeIf(List<PublicationContent>::isNotEmpty)
                ?: item.plainText.asTextPublicationContent(item.id)
        }
    }
}

data class ReadingLocator(
    val spineItemId: SpineItemId,
    val normalizedCodePointOffset: Long,
    val contentOrdinal: Int = 0,
    val locatorVersion: Int = CURRENT_VERSION,
) {
    init {
        require(normalizedCodePointOffset >= 0) { "Reading offset must not be negative" }
        require(contentOrdinal >= 0) { "Reading content ordinal must not be negative" }
        require(locatorVersion > 0) { "Locator version must be positive" }
    }

    companion object {
        const val CURRENT_VERSION = 2
    }
}

fun ReadingLocator.precedes(other: ReadingLocator): Boolean =
    spineItemId == other.spineItemId && (
        normalizedCodePointOffset < other.normalizedCodePointOffset ||
            (normalizedCodePointOffset == other.normalizedCodePointOffset && contentOrdinal < other.contentOrdinal)
        )

sealed interface PublicationContent {
    val startInclusive: ReadingLocator
    val endExclusive: ReadingLocator

    data class Text(
        override val startInclusive: ReadingLocator,
        override val endExclusive: ReadingLocator,
        val text: String,
        val paragraphIndex: Int,
    ) : PublicationContent

    data class Image(
        override val startInclusive: ReadingLocator,
        override val endExclusive: ReadingLocator,
        val dataUri: String,
        val description: String?,
    ) : PublicationContent
}

data class ReadingSlice(
    val startInclusive: ReadingLocator,
    val endExclusive: ReadingLocator,
    val plainText: String,
    val richHtml: SanitizedHtml?,
    val spineTitle: String?,
    val wholeBookProgress: Double,
    val initialViewportFraction: Double = 0.0,
    val structuredContent: List<PublicationContent> = emptyList(),
)

enum class ReadingSurface(
    val requiresEditor: Boolean,
    val supportsRichContent: Boolean,
    val targetCodePoints: Int,
    val supportsStructuredContent: Boolean = false,
) {
    TOOL_WINDOW(requiresEditor = false, supportsRichContent = true, targetCodePoints = 20_000),
    DOCUMENTATION_POPUP(requiresEditor = true, supportsRichContent = true, targetCodePoints = 2_000),
    COMPLETION_POPUP(requiresEditor = true, supportsRichContent = false, targetCodePoints = 600),
    COMMENT_INLAY(requiresEditor = true, supportsRichContent = false, targetCodePoints = 160),
    DISPERSED_COMMENTS(
        requiresEditor = true,
        supportsRichContent = false,
        targetCodePoints = 20_000,
        supportsStructuredContent = true,
    ),
    STATUS_BAR(requiresEditor = false, supportsRichContent = false, targetCodePoints = 72),
}

data class ReadingSession(
    val bookId: BookId,
    val locator: ReadingLocator,
)

sealed interface ImportResult {
    data class Imported(
        val book: Book,
        val duplicate: Boolean,
        val warnings: List<String> = book.warnings,
    ) : ImportResult

    data class Failed(
        val sourceFileName: String,
        val code: String,
        val message: String,
    ) : ImportResult
}

private fun String.asTextPublicationContent(spineItemId: SpineItemId): List<PublicationContent> {
    if (isBlank()) return emptyList()
    val result = mutableListOf<PublicationContent>()
    var charOffset = 0
    var codePointOffset = 0L
    var paragraphIndex = 0
    while (charOffset < length) {
        while (charOffset < length && this[charOffset].isWhitespace()) {
            val next = offsetByCodePoints(charOffset, 1)
            codePointOffset += substring(charOffset, next).codePointCount(0, next - charOffset)
            charOffset = next
        }
        if (charOffset >= length) break
        var endChar = charOffset
        while (endChar < length && this[endChar] != '\n') endChar += 1
        val paragraph = substring(charOffset, endChar).trim()
        if (paragraph.isNotEmpty()) {
            val leading = substring(charOffset, endChar).indexOf(paragraph)
            val startChar = charOffset + leading
            val startOffset = codePointOffset + substring(charOffset, startChar).codePointCount(0, startChar - charOffset)
            val lengthInCodePoints = paragraph.codePointCount(0, paragraph.length).toLong()
            result += PublicationContent.Text(
                startInclusive = ReadingLocator(spineItemId, startOffset),
                endExclusive = ReadingLocator(spineItemId, startOffset + lengthInCodePoints),
                text = paragraph,
                paragraphIndex = paragraphIndex,
            )
            paragraphIndex += 1
        }
        codePointOffset += substring(charOffset, endChar).codePointCount(0, endChar - charOffset)
        charOffset = endChar
    }
    return result
}
