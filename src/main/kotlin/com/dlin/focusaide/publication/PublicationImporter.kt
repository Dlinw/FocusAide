package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.TocEntry
import java.nio.file.Path

data class ImportedPublication(
    val title: String,
    val author: String?,
    val format: BookFormat,
    val spine: List<SpineItem>,
    val tableOfContents: List<TocEntry>,
    val warnings: List<String> = emptyList(),
)

interface PublicationImporter {
    fun supports(source: Path): Boolean

    @Throws(PublicationImportException::class)
    fun importPublication(source: Path): ImportedPublication

    @Throws(PublicationImportException::class)
    fun importPublication(
        source: Path,
        cancellationProbe: CancellationProbe = CancellationProbe.NONE,
        textEncodingOverride: String? = null,
    ): ImportedPublication {
        cancellationProbe.checkCanceled()
        return importPublication(source)
    }
}

class PublicationImportException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class CompositePublicationImporter(
    private val importers: List<PublicationImporter>,
) : PublicationImporter {
    override fun supports(source: Path): Boolean = importers.any { it.supports(source) }

    override fun importPublication(source: Path): ImportedPublication =
        importPublication(source, CancellationProbe.NONE, textEncodingOverride = null)

    override fun importPublication(
        source: Path,
        cancellationProbe: CancellationProbe,
        textEncodingOverride: String?,
    ): ImportedPublication {
        cancellationProbe.checkCanceled()
        val importer = importers.firstOrNull { it.supports(source) }
            ?: throw PublicationImportException("unsupported-format", "Unsupported publication format")
        return importer.importPublication(source, cancellationProbe, textEncodingOverride)
    }
}
