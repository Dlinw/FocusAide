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
) {
    init {
        require(spine.isNotEmpty()) { "A book document must have a readable spine" }
        require(spine.map { it.id }.toSet().size == spine.size) { "Spine item IDs must be unique" }
    }

    fun spineIndex(id: SpineItemId): Int = spine.indexOfFirst { it.id == id }

    fun richHtml(id: SpineItemId): SanitizedHtml? {
        val item = spine.getOrNull(spineIndex(id)) ?: return null
        return item.sanitizedHtml.takeIf { it.value.isNotBlank() } ?: richHtmlLoader?.invoke(item)
    }
}

data class ReadingLocator(
    val spineItemId: SpineItemId,
    val normalizedCodePointOffset: Long,
    val locatorVersion: Int = CURRENT_VERSION,
) {
    init {
        require(normalizedCodePointOffset >= 0) { "Reading offset must not be negative" }
        require(locatorVersion > 0) { "Locator version must be positive" }
    }

    companion object {
        const val CURRENT_VERSION = 1
    }
}

data class ReadingSlice(
    val startInclusive: ReadingLocator,
    val endExclusive: ReadingLocator,
    val plainText: String,
    val richHtml: SanitizedHtml?,
    val spineTitle: String?,
    val wholeBookProgress: Double,
    val initialViewportFraction: Double = 0.0,
)

enum class ReadingSurface(
    val requiresEditor: Boolean,
    val supportsRichContent: Boolean,
    val targetCodePoints: Int,
) {
    TOOL_WINDOW(requiresEditor = false, supportsRichContent = true, targetCodePoints = 20_000),
    DOCUMENTATION_POPUP(requiresEditor = true, supportsRichContent = true, targetCodePoints = 2_000),
    COMPLETION_POPUP(requiresEditor = true, supportsRichContent = false, targetCodePoints = 600),
    COMMENT_INLAY(requiresEditor = true, supportsRichContent = false, targetCodePoints = 160),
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
