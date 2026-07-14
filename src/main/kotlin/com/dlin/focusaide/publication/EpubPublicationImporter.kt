package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.domain.TocEntry
import org.jsoup.Jsoup
import org.jsoup.nodes.Element as HtmlElement
import org.jsoup.parser.Parser
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry

class EpubPublicationImporter(
    private val limits: PublicationImportLimits = PublicationImportLimits(),
) : PublicationImporter {
    override fun supports(source: Path): Boolean = source.fileName?.toString().orEmpty().endsWith(".epub", ignoreCase = true)

    override fun importPublication(source: Path): ImportedPublication =
        importPublication(source, CancellationProbe.NONE, textEncodingOverride = null)

    override fun importPublication(
        source: Path,
        cancellationProbe: CancellationProbe,
        textEncodingOverride: String?,
    ): ImportedPublication {
        cancellationProbe.checkCanceled()
        val warnings = mutableListOf<String>()
        try {
            EpubArchive.open(source, limits, cancellationProbe).use { archive ->
                inspectContainerConformance(archive, warnings)
                cancellationProbe.checkCanceled()
                val packagePath = findPackagePath(archive, warnings)
                val packageDocument = SecurePublicationXml.parse(
                    archive.read(packagePath, MAX_PACKAGE_BYTES),
                    "EPUB package document",
                )
                cancellationProbe.checkCanceled()
                rejectFixedLayout(packageDocument)

                val manifest = readManifest(packageDocument, packagePath, archive, warnings)
                val spineElement = packageDocument.documentElement.descendants("spine").firstOrNull()
                    ?: throw PublicationImportException("no-readable-spine", "The EPUB does not define a reading order")
                inspectEncryptionMetadata(
                    archive = archive,
                    manifest = manifest,
                    readingOrderIds = spineElement.directChildren("itemref")
                        .mapTo(mutableSetOf()) { it.getAttribute("idref").trim() },
                )
                val metadata = readMetadata(packageDocument, source, warnings)
                val spineTargets = spineElement.directChildren("itemref").mapNotNull { reference ->
                    val id = reference.getAttribute("idref").trim()
                    val path = manifest[id]?.path
                    if (id.isBlank() || path == null) null else path to SpineItemId(id)
                }.toMap()
                val sanitizer = PublicationHtmlSanitizer(
                    archive,
                    warnings,
                    limits,
                    cancellationProbe,
                    spineTargets,
                )
                val spine = readSpine(spineElement, manifest, archive, sanitizer, warnings)
                cancellationProbe.checkCanceled()
                if (spine.isEmpty()) {
                    throw PublicationImportException("no-readable-spine", "The EPUB has no readable spine documents")
                }

                val pathToSpine = spine.associate { item ->
                    manifest.getValue(item.id.value).path!! to item
                }
                val tableOfContents = readTableOfContents(
                    packageDocument = packageDocument,
                    manifest = manifest,
                    archive = archive,
                    pathToSpine = pathToSpine,
                    warnings = warnings,
                )
                cancellationProbe.checkCanceled()
                val tocTitles = flatten(tableOfContents).associate { it.spineItemId to it.title }
                val titledSpine = spine.map { item ->
                    if (item.title.isNullOrBlank()) item.copy(title = tocTitles[item.id]) else item
                }
                return ImportedPublication(
                    title = metadata.title,
                    author = metadata.author,
                    format = BookFormat.EPUB,
                    spine = titledSpine,
                    tableOfContents = tableOfContents,
                    warnings = warnings,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: PublicationImportException) {
            throw error
        } catch (error: Exception) {
            throw PublicationImportException("invalid-epub", "The EPUB could not be imported safely", error)
        }
    }

    private fun inspectContainerConformance(archive: EpubArchive, warnings: MutableList<String>) {
        if (!archive.contains("mimetype")) {
            warnings.addOnce("The EPUB is missing its mimetype marker")
            return
        }
        val mimetype = archive.read("mimetype", 128).toString(StandardCharsets.US_ASCII)
        if (mimetype != EPUB_MIMETYPE) warnings.addOnce("The EPUB has a non-standard mimetype marker")
        if (archive.firstEntryPath != "mimetype" || archive.entryMethod("mimetype") != ZipEntry.STORED) {
            warnings.addOnce("The EPUB mimetype marker is not first and uncompressed")
        }
    }

    private fun inspectEncryptionMetadata(
        archive: EpubArchive,
        manifest: Map<String, ManifestItem>,
        readingOrderIds: Set<String>,
    ) {
        if (!archive.contains(ENCRYPTION_PATH)) return
        val document = SecurePublicationXml.parse(
            archive.read(ENCRYPTION_PATH, MAX_XML_BYTES),
            "EPUB encryption document",
        )

        val root = document.documentElement
        val rootChildren = directElementChildren(root)
        if (elementName(root) != "encryption" || hasNonWhitespaceText(root)) rejectUnsupportedEncryption()
        if (rootChildren.isEmpty()) return
        if (
            root.namespaceURI != OCF_CONTAINER_NAMESPACE ||
            rootChildren.any { !isXmlEncryptionElement(it, "EncryptedData") } ||
            root.descendants("EncryptedData").size != rootChildren.size
        ) {
            rejectUnsupportedEncryption()
        }

        rootChildren.forEach { encryptedData ->
            if (!isSupportedFontObfuscation(encryptedData, archive, manifest, readingOrderIds)) {
                rejectUnsupportedEncryption()
            }
        }
    }

    private fun isSupportedFontObfuscation(
        encryptedData: Element,
        archive: EpubArchive,
        manifest: Map<String, ManifestItem>,
        readingOrderIds: Set<String>,
    ): Boolean {
        if (hasNonWhitespaceText(encryptedData)) return false
        val encryptedDataChildren = directElementChildren(encryptedData)
        if (
            encryptedDataChildren.size != 2 ||
            !isXmlEncryptionElement(encryptedDataChildren[0], "EncryptionMethod") ||
            !isXmlEncryptionElement(encryptedDataChildren[1], "CipherData")
        ) {
            return false
        }

        val encryptionMethod = encryptedDataChildren[0]
        if (directElementChildren(encryptionMethod).isNotEmpty() || hasNonWhitespaceText(encryptionMethod)) return false
        val algorithm = encryptionMethod.getAttribute("Algorithm")
        if (!encryptionMethod.hasAttribute("Algorithm") || algorithm !in FONT_OBFUSCATION_ALGORITHMS) return false

        val cipherData = encryptedDataChildren[1]
        if (hasNonWhitespaceText(cipherData)) return false
        val cipherDataChildren = directElementChildren(cipherData)
        if (cipherDataChildren.size != 1 || !isXmlEncryptionElement(cipherDataChildren.single(), "CipherReference")) {
            return false
        }

        val cipherReference = cipherDataChildren.single()
        if (directElementChildren(cipherReference).isNotEmpty() || hasNonWhitespaceText(cipherReference)) return false
        if (!cipherReference.hasAttribute("URI")) return false
        val rawUri = cipherReference.getAttribute("URI")
        if (
            rawUri.isBlank() ||
            rawUri != rawUri.trim() ||
            rawUri.any(Char::isWhitespace) ||
            '?' in rawUri ||
            '#' in rawUri
        ) {
            return false
        }

        val reference = try {
            archive.resolve(ARCHIVE_ROOT, rawUri)
        } catch (_: PublicationImportException) {
            return false
        }
        val path = (reference as? PublicationReference.Local)?.path ?: return false
        if (!archive.contains(path)) return false

        val manifestItems = manifest.values.filter { it.path == path }
        if (
            manifestItems.any { it.id in readingOrderIds || "nav" in it.properties } ||
            manifestItems.any { !isFontMediaType(it.mediaType) }
        ) {
            return false
        }
        val extension = path.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
        return extension in FONT_EXTENSIONS || manifestItems.any { isFontMediaType(it.mediaType) }
    }

    private fun isFontMediaType(mediaType: String): Boolean =
        mediaType.startsWith("font/") || mediaType in LEGACY_FONT_MEDIA_TYPES

    private fun directElementChildren(element: Element): List<Element> = buildList {
        val nodes = element.childNodes
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.nodeType == Node.ELEMENT_NODE) add(node as Element)
        }
    }

    private fun hasNonWhitespaceText(element: Element): Boolean {
        val nodes = element.childNodes
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (
                node.nodeType in setOf(Node.TEXT_NODE, Node.CDATA_SECTION_NODE) &&
                !node.nodeValue.isNullOrBlank()
            ) {
                return true
            }
        }
        return false
    }

    private fun isXmlEncryptionElement(element: Element, expectedName: String): Boolean =
        elementName(element) == expectedName && element.namespaceURI == XML_ENCRYPTION_NAMESPACE

    private fun elementName(element: Element): String = element.localName ?: element.nodeName.substringAfter(':')

    private fun rejectUnsupportedEncryption(): Nothing = throw PublicationImportException(
        "drm-unsupported",
        "Encrypted or DRM-protected EPUB resources are unsupported",
    )

    private fun findPackagePath(archive: EpubArchive, warnings: MutableList<String>): String {
        if (!archive.contains(CONTAINER_PATH)) {
            val fallback = archive.paths().firstOrNull { it.endsWith(".opf", ignoreCase = true) }
                ?: throw PublicationImportException("invalid-epub", "The EPUB container does not identify a package document")
            warnings.addOnce("The EPUB container file is missing; a package document was inferred")
            return fallback
        }
        val container = SecurePublicationXml.parse(
            archive.read(CONTAINER_PATH, MAX_XML_BYTES),
            "EPUB container document",
        )
        val roots = container.documentElement.descendants("rootfile")
        val root = roots.firstOrNull {
            it.getAttribute("media-type") == PACKAGE_MEDIA_TYPE
        } ?: roots.firstOrNull()
            ?: throw PublicationImportException("invalid-epub", "The EPUB container does not identify a package document")
        val rawPath = root.getAttribute("full-path")
        val resolved = archive.resolve(ARCHIVE_ROOT, rawPath)
        val path = (resolved as? PublicationReference.Local)?.path
            ?: throw PublicationImportException("invalid-epub", "The EPUB package path is invalid")
        if (!archive.contains(path)) {
            throw PublicationImportException("invalid-epub", "The EPUB package document is missing")
        }
        if (roots.size > 1) warnings.addOnce("The EPUB contains multiple package documents; the first supported package was used")
        return path
    }

    private fun rejectFixedLayout(document: Document) {
        val fixed = document.documentElement.descendants("meta").any { meta ->
            val property = meta.getAttribute("property").trim().lowercase(Locale.ROOT)
            val name = meta.getAttribute("name").trim().lowercase(Locale.ROOT)
            val value = (meta.textContent.ifBlank { meta.getAttribute("content") }).trim().lowercase(Locale.ROOT)
            (property == "rendition:layout" && value == "pre-paginated") ||
                (name.contains("fixed-layout") && value in setOf("true", "yes", "pre-paginated"))
        }
        if (fixed) {
            throw PublicationImportException("fixed-layout-unsupported", "Fixed-layout EPUB files are unsupported")
        }
    }

    private fun readMetadata(document: Document, source: Path, warnings: MutableList<String>): PublicationMetadata {
        val title = document.documentElement.descendants("title")
            .firstOrNull { it.textContent.isNotBlank() }
            ?.textContent
            ?.trim()
            ?: source.fileName.toString().substringBeforeLast('.').also {
                warnings.addOnce("The EPUB title is missing; the source file name was used")
            }
        val author = document.documentElement.descendants("creator")
            .firstOrNull { it.textContent.isNotBlank() }
            ?.textContent
            ?.trim()
        return PublicationMetadata(title, author)
    }

    private fun readManifest(
        document: Document,
        packagePath: String,
        archive: EpubArchive,
        warnings: MutableList<String>,
    ): Map<String, ManifestItem> {
        val manifestElement = document.documentElement.descendants("manifest").firstOrNull()
            ?: throw PublicationImportException("invalid-epub", "The EPUB package manifest is missing")
        val result = linkedMapOf<String, ManifestItem>()
        manifestElement.directChildren("item").forEach { element ->
            val id = element.getAttribute("id").trim()
            val href = element.getAttribute("href").trim()
            if (id.isEmpty() || href.isEmpty()) {
                warnings.addOnce("An incomplete manifest item was ignored")
                return@forEach
            }
            if (id in result) {
                throw PublicationImportException("invalid-epub", "The EPUB manifest contains duplicate identifiers")
            }
            val reference = archive.resolve(packagePath, href)
            val path = when (reference) {
                is PublicationReference.Local -> reference.path
                is PublicationReference.External -> {
                    warnings.addOnce("Remote manifest resources were blocked")
                    null
                }
                PublicationReference.Blocked -> {
                    warnings.addOnce("Unsafe manifest resources were blocked")
                    null
                }
            }
            if (path != null && !archive.contains(path)) warnings.addOnce("A manifest resource is missing from the EPUB archive")
            val properties = element.getAttribute("properties")
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .toSet()
            result[id] = ManifestItem(
                id = id,
                path = path,
                mediaType = element.getAttribute("media-type").trim().lowercase(Locale.ROOT),
                properties = properties,
            )
        }
        return result
    }

    private fun readSpine(
        spineElement: Element,
        manifest: Map<String, ManifestItem>,
        archive: EpubArchive,
        sanitizer: PublicationHtmlSanitizer,
        warnings: MutableList<String>,
    ): List<SpineItem> {
        val result = mutableListOf<SpineItem>()
        val seen = mutableSetOf<String>()
        spineElement.directChildren("itemref").forEach { reference ->
            val id = reference.getAttribute("idref").trim()
            if (id.isEmpty() || !seen.add(id)) {
                warnings.addOnce("A duplicate or incomplete spine reference was ignored")
                return@forEach
            }
            if (reference.getAttribute("linear").equals("no", ignoreCase = true)) return@forEach
            val item = manifest[id]
            if (item == null || item.path == null || !archive.contains(item.path)) {
                warnings.addOnce("An unreadable spine reference was ignored")
                return@forEach
            }
            val inferredXhtml = item.path.endsWith(".xhtml", ignoreCase = true) ||
                item.path.endsWith(".html", ignoreCase = true) ||
                item.path.endsWith(".htm", ignoreCase = true)
            if (item.mediaType !in XHTML_MEDIA_TYPES && !inferredXhtml) {
                warnings.addOnce("An unsupported spine media type was ignored")
                return@forEach
            }
            if (item.mediaType !in XHTML_MEDIA_TYPES) warnings.addOnce("A spine media type was inferred from its file name")
            if ("scripted" in item.properties) warnings.addOnce("Active or scripted EPUB content was removed")
            val chapter = sanitizer.extract(item.path, archive.read(item.path, MAX_CHAPTER_BYTES))
            if (chapter.plainText.isEmpty() && chapter.html.value.isEmpty()) {
                warnings.addOnce("An empty spine document was ignored")
                return@forEach
            }
            result += SpineItem(
                id = SpineItemId(id),
                title = chapter.title,
                plainText = chapter.plainText,
                sanitizedHtml = chapter.html,
                sourcePath = item.path,
                anchors = chapter.anchors,
            )
        }
        return result
    }

    private fun readTableOfContents(
        packageDocument: Document,
        manifest: Map<String, ManifestItem>,
        archive: EpubArchive,
        pathToSpine: Map<String, SpineItem>,
        warnings: MutableList<String>,
    ): List<TocEntry> {
        val navigation = manifest.values.firstOrNull { "nav" in it.properties && it.path != null }
        if (navigation?.path != null && archive.contains(navigation.path)) {
            val entries = readEpub3Navigation(navigation.path, archive, pathToSpine, warnings)
            if (entries.isNotEmpty()) return entries
        }

        val spine = packageDocument.documentElement.descendants("spine").firstOrNull()
        val ncxId = spine?.getAttribute("toc")?.trim().orEmpty()
        val ncx = manifest[ncxId] ?: manifest.values.firstOrNull {
            it.mediaType == NCX_MEDIA_TYPE || it.path?.endsWith(".ncx", ignoreCase = true) == true
        }
        if (ncx?.path != null && archive.contains(ncx.path)) {
            val entries = readEpub2Navigation(ncx.path, archive, pathToSpine, warnings)
            if (entries.isNotEmpty()) return entries
        }

        warnings.addOnce("The EPUB table of contents is unavailable")
        return emptyList()
    }

    private fun readEpub3Navigation(
        navigationPath: String,
        archive: EpubArchive,
        pathToSpine: Map<String, SpineItem>,
        warnings: MutableList<String>,
    ): List<TocEntry> {
        val document = ByteArrayInputStream(archive.read(navigationPath, MAX_XML_BYTES)).use { input ->
            Jsoup.parse(input, null, navigationPath, Parser.xmlParser().setMaxDepth(256))
        }
        val toc = document.select("nav").firstOrNull { nav ->
            nav.attributes().asList().any { attribute ->
                (attribute.key == "epub:type" || attribute.key.endsWith(":type")) &&
                    attribute.value.split(Regex("\\s+")).contains("toc")
            }
        } ?: document.selectFirst("nav")
        val list = toc?.children()?.firstOrNull { it.normalName() == "ol" } ?: return emptyList()
        return parseHtmlTocList(list, navigationPath, archive, pathToSpine, warnings)
    }

    private fun parseHtmlTocList(
        list: HtmlElement,
        navigationPath: String,
        archive: EpubArchive,
        pathToSpine: Map<String, SpineItem>,
        warnings: MutableList<String>,
    ): List<TocEntry> = list.children().filter { it.normalName() == "li" }.mapNotNull { listItem ->
        val labelElement = listItem.children().firstOrNull { it.normalName() in setOf("a", "span") }
        val nested = listItem.children().firstOrNull { it.normalName() == "ol" }
        val children = nested?.let { parseHtmlTocList(it, navigationPath, archive, pathToSpine, warnings) }.orEmpty()
        val title = labelElement?.text()?.trim().orEmpty().ifBlank { children.firstOrNull()?.title.orEmpty() }
        val href = labelElement?.takeIf { it.normalName() == "a" }?.attr("href").orEmpty()
        val target = when {
            href.isNotEmpty() -> when (val resolved = archive.resolve(navigationPath, href)) {
                is PublicationReference.Local -> pathToSpine[resolved.path]?.let { item ->
                    item to resolved.fragment?.let(item.anchors::get).orZero()
                }
                else -> null
            }
            else -> children.firstOrNull()?.let { child ->
                pathToSpine.values.firstOrNull { it.id == child.spineItemId } to child.normalizedCodePointOffset
            }
        }
        val targetItem = target?.first
        if (title.isBlank() || targetItem == null) {
            warnings.addOnce("An invalid table-of-contents entry was ignored")
            null
        } else {
            TocEntry(title, targetItem.id, children, target.second)
        }
    }

    private fun readEpub2Navigation(
        navigationPath: String,
        archive: EpubArchive,
        pathToSpine: Map<String, SpineItem>,
        warnings: MutableList<String>,
    ): List<TocEntry> {
        val document = SecurePublicationXml.parse(
            archive.read(navigationPath, MAX_XML_BYTES),
            "EPUB NCX navigation document",
            allowDoctype = true,
        )
        val navMap = document.documentElement.descendants("navMap").firstOrNull() ?: return emptyList()
        return parseNcxPoints(navMap.directChildren("navPoint"), navigationPath, archive, pathToSpine, warnings)
    }

    private fun parseNcxPoints(
        points: List<Element>,
        navigationPath: String,
        archive: EpubArchive,
        pathToSpine: Map<String, SpineItem>,
        warnings: MutableList<String>,
    ): List<TocEntry> = points.mapNotNull { point ->
        val label = point.descendants("navLabel").firstOrNull()?.descendants("text")?.firstOrNull()?.textContent?.trim().orEmpty()
        val source = point.directChildren("content").firstOrNull()?.getAttribute("src").orEmpty()
        val target = when (val resolved = archive.resolve(navigationPath, source)) {
            is PublicationReference.Local -> pathToSpine[resolved.path]?.let { item ->
                item to resolved.fragment?.let(item.anchors::get).orZero()
            }
            else -> null
        }
        val children = parseNcxPoints(point.directChildren("navPoint"), navigationPath, archive, pathToSpine, warnings)
        if (label.isBlank() || target == null) {
            warnings.addOnce("An invalid NCX entry was ignored")
            null
        } else {
            TocEntry(label, target.first.id, children, target.second)
        }
    }

    private fun flatten(entries: List<TocEntry>): List<TocEntry> = entries.flatMap { listOf(it) + flatten(it.children) }

    private data class PublicationMetadata(val title: String, val author: String?)

    private data class ManifestItem(
        val id: String,
        val path: String?,
        val mediaType: String,
        val properties: Set<String>,
    )

    companion object {
        private const val EPUB_MIMETYPE = "application/epub+zip"
        private const val CONTAINER_PATH = "META-INF/container.xml"
        private const val ENCRYPTION_PATH = "META-INF/encryption.xml"
        private const val ARCHIVE_ROOT = "__container_root__"
        private const val OCF_CONTAINER_NAMESPACE = "urn:oasis:names:tc:opendocument:xmlns:container"
        private const val XML_ENCRYPTION_NAMESPACE = "http://www.w3.org/2001/04/xmlenc#"
        private const val IDPF_FONT_OBFUSCATION = "http://www.idpf.org/2008/embedding"
        private const val ADOBE_FONT_MANGLING = "http://ns.adobe.com/pdf/enc#RC"
        private const val PACKAGE_MEDIA_TYPE = "application/oebps-package+xml"
        private const val NCX_MEDIA_TYPE = "application/x-dtbncx+xml"
        private const val MAX_XML_BYTES = 8L * 1024 * 1024
        private const val MAX_PACKAGE_BYTES = 16L * 1024 * 1024
        private const val MAX_CHAPTER_BYTES = 64L * 1024 * 1024
        private val XHTML_MEDIA_TYPES = setOf("application/xhtml+xml", "text/html")
        private val FONT_OBFUSCATION_ALGORITHMS = setOf(IDPF_FONT_OBFUSCATION, ADOBE_FONT_MANGLING)
        private val FONT_EXTENSIONS = setOf("otf", "ttf", "woff", "woff2")
        private val LEGACY_FONT_MEDIA_TYPES = setOf(
            "application/font-sfnt",
            "application/font-woff",
            "application/vnd.ms-opentype",
            "application/x-font-otf",
            "application/x-font-opentype",
            "application/x-font-sfnt",
            "application/x-font-ttf",
            "application/x-font-truetype",
            "application/x-font-woff",
            "application/x-font-woff2",
        )
    }
}

private fun Long?.orZero(): Long = this ?: 0L
