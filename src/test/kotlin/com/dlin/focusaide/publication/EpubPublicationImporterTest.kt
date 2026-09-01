package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.library.SqliteManagedLibrary
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubPublicationImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun importsEpub3MetadataSpineAndNestedNavigationThroughThePublicationSeam() {
        val source = temporaryFolder.newFile("guide.EPUB").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Read safely."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Keep the reading position."),
            ),
        )

        val importer: PublicationImporter = EpubPublicationImporter()

        assertTrue(importer.supports(source))
        val publication = importer.importPublication(source)

        assertEquals("FocusAide Guide", publication.title)
        assertEquals("Example Author", publication.author)
        assertEquals(BookFormat.EPUB, publication.format)
        assertEquals(listOf("intro", "deep-dive"), publication.spine.map { it.id.value })
        assertEquals(listOf("Read safely.", "Keep the reading position."), publication.spine.map { it.plainText })
        assertEquals("Start", publication.tableOfContents.single().title)
        assertEquals("intro", publication.tableOfContents.single().spineItemId.value)
        assertEquals("Details", publication.tableOfContents.single().children.single().title)
        assertEquals("deep-dive", publication.tableOfContents.single().children.single().spineItemId.value)
    }

    @Test
    fun importsEpub2NavigationWithoutLoadingItsExternalNcxDoctype() {
        val source = temporaryFolder.newFile("legacy.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB2_PACKAGE,
                "EPUB/toc.ncx" to EPUB2_NCX,
                "EPUB/legacy.xhtml" to chapter("Legacy", "Still readable."),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)

        assertEquals("Legacy Book", publication.title)
        assertEquals("legacy", publication.spine.single().id.value)
        assertEquals("Legacy chapter", publication.tableOfContents.single().title)
        assertEquals("legacy", publication.tableOfContents.single().spineItemId.value)
    }

    @Test
    fun rejectsEntityDeclarationsInBomlessUtf16NcxDocuments() {
        listOf(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE).forEach { charset ->
            val source = temporaryFolder.newFile("entity-${charset.name()}.epub").toPath()
            val unsafeNcx = EPUB2_NCX
                .replace("UTF-8", charset.name())
                .replace(
                    "<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\">",
                    "<!DOCTYPE ncx [<!ENTITY injected \"Expanded entity text\">]>",
                )
                .replace("Legacy chapter", "&injected;")
                .trimIndent()
                .toByteArray(charset)
            writeEpub(
                source,
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to CONTAINER,
                    "EPUB/package.opf" to EPUB2_PACKAGE,
                    "EPUB/toc.ncx" to unsafeNcx,
                    "EPUB/legacy.xhtml" to chapter("Legacy", "Still readable."),
                ),
            )

            val error = assertThrows(PublicationImportException::class.java) {
                EpubPublicationImporter().importPublication(source)
            }

            assertEquals("Unexpected result for ${charset.name()}", "unsafe-xml", error.code)
        }
    }

    @Test
    fun resolvesTableOfContentsFragmentsToStableCodePointOffsets() {
        val source = temporaryFolder.newFile("fragment-toc.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Start."),
                "EPUB/deep-dive.xhtml" to chapter(
                    "Deep Dive",
                    "Before the anchor. <span id=\"details\">Details start here.</span>",
                ),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)
        val details = publication.tableOfContents.single().children.single()
        val deepDive = publication.spine.single { it.id.value == "deep-dive" }

        assertTrue(details.normalizedCodePointOffset > 0)
        assertEquals(deepDive.anchors.getValue("details"), details.normalizedCodePointOffset)
    }

    @Test
    fun anchorOffsetsShareTheNormalizedRichTextCoordinateSystem() {
        val source = temporaryFolder.newFile("normalized-fragments.epub").toPath()
        val navigation = EPUB3_NAV.replace("#details", "#xml-details")
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to navigation,
                "EPUB/intro.xhtml" to chapter("Introduction", "Start."),
                "EPUB/deep-dive.xhtml" to chapter(
                    "Deep Dive",
                    "🙂 Before  <span id=\"details\" xml:id=\"xml-details\">  Details</span>  after.",
                ),
            ),
        )
        val expectedText = "🙂 Before Details after."
        val expectedOffset = expectedText.codePointCount(0, expectedText.indexOf("Details")).toLong()
        val dataDirectory = temporaryFolder.newFolder("normalized-fragment-library").toPath()

        SqliteManagedLibrary.open(dataDirectory).use { library ->
            val imported = library.importBook(source) as ImportResult.Imported
            val document = library.document(imported.book.id) ?: error("Missing imported document")
            val chapter = document.spine.single { it.id.value == "deep-dive" }
            val richHtml = document.richHtml(chapter.id)?.value ?: error("Missing rendered chapter")

            assertEquals(expectedText, chapter.plainText)
            assertEquals(expectedText, Jsoup.parse(richHtml).text())
            assertEquals(expectedOffset, chapter.anchors.getValue("details"))
            assertEquals(expectedOffset, chapter.anchors.getValue("xml-details"))
            assertEquals(expectedOffset, document.tableOfContents.single().children.single().normalizedCodePointOffset)
        }
    }

    @Test
    fun removesScriptsRemoteResourcesAndActiveLinksFromReadableContent() {
        val source = temporaryFolder.newFile("unsafe-content.epub").toPath()
        val unsafeChapter = """
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>Unsafe</title></head>
              <body onclick="steal()">
                <script>steal()</script>
                <p style="color: red">Safe text.
                  <a href="https://example.com/docs">External docs</a>
                  <a href="deep-dive.xhtml#details">Internal details</a>
                  <a href="javascript:steal()">Bad action</a>
                </p>
                <img src="https://example.com/tracker.png"/>
                <img src="cover.png" alt="Local cover"/>
              </body>
            </html>
        """
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to unsafeChapter,
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "More text."),
                "EPUB/cover.png" to TINY_PNG,
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)
        val html = renderFirstChapter(source, "unsafe-render-library")

        assertTrue(html.contains("Safe text."))
        assertFalse(html.contains("<script"))
        assertFalse(html.contains("onclick"))
        assertFalse(html.contains("style="))
        assertFalse(html.contains("javascript:"))
        assertFalse(html.contains("tracker.png"))
        assertTrue(html.contains("data-focusaide-external-href=\"https://example.com/docs\""))
        assertTrue(html.contains("focusaide-spine://open?id=deep-dive"))
        assertTrue(html.contains("data:image/png;base64,"))
        assertTrue(publication.warnings.any { it.contains("scripted", ignoreCase = true) })
        assertTrue(publication.warnings.any { it.contains("Remote images", ignoreCase = true) })
    }

    @Test
    fun rejectsArchiveEntriesThatCanEscapeThePublicationRoot() {
        val source = temporaryFolder.newFile("traversal.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "../outside.xhtml" to chapter("Outside", "Must not be reachable."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("unsafe-archive-entry", error.code)
    }

    @Test
    fun rejectsXmlEntityDeclarationsBeforeTheyCanReadLocalFiles() {
        val source = temporaryFolder.newFile("xxe.epub").toPath()
        val unsafePackage = EPUB3_PACKAGE
            .replace(
                "<package version=\"3.0\"",
                "<!DOCTYPE package [<!ENTITY secret SYSTEM \"file:///etc/passwd\">]>\n<package version=\"3.0\"",
            )
            .replace("FocusAide Guide", "&secret;")
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to unsafePackage,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Safe."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("unsafe-xml", error.code)
    }

    @Test
    fun rejectsExcessivelyNestedContainerPackageAndNcxDocuments() {
        val fixtures = listOf(
            ExcessivelyNestedXmlFixture(
                name = "container",
                container = CONTAINER.withNestedWrappers("<rootfiles>", "</rootfiles>"),
                packageDocument = EPUB3_PACKAGE,
                navigationPath = "EPUB/nav.xhtml",
                navigationDocument = EPUB3_NAV,
                chapterPath = "EPUB/intro.xhtml",
            ),
            ExcessivelyNestedXmlFixture(
                name = "package",
                container = CONTAINER,
                packageDocument = EPUB3_PACKAGE.withNestedWrappers(
                    "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">",
                    "</spine>",
                ),
                navigationPath = "EPUB/nav.xhtml",
                navigationDocument = EPUB3_NAV,
                chapterPath = "EPUB/intro.xhtml",
            ),
            ExcessivelyNestedXmlFixture(
                name = "ncx",
                container = CONTAINER,
                packageDocument = EPUB2_PACKAGE,
                navigationPath = "EPUB/toc.ncx",
                navigationDocument = EPUB2_NCX.withNestedWrappers("<navMap>", "</navMap>"),
                chapterPath = "EPUB/legacy.xhtml",
            ),
        )

        fixtures.forEach { fixture ->
            val source = temporaryFolder.newFile("deep-${fixture.name}.epub").toPath()
            writeEpub(
                source,
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to fixture.container,
                    "EPUB/package.opf" to fixture.packageDocument,
                    fixture.navigationPath to fixture.navigationDocument,
                    fixture.chapterPath to chapter("Readable", "Safe."),
                    "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Safe."),
                ),
            )

            val error = assertThrows(PublicationImportException::class.java) {
                EpubPublicationImporter().importPublication(source)
            }

            assertEquals("Unexpected result for ${fixture.name}", "xml-depth-limit", error.code)
        }
    }

    @Test
    fun acceptsXmlBeyondTheJaxpDefaultDepthWithinThePluginLimit() {
        val source = temporaryFolder.newFile("deep-but-valid.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER.withNestedWrappers(
                    "<rootfiles>",
                    "</rootfiles>",
                    count = 128,
                ),
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)

        assertEquals("FocusAide Guide", publication.title)
        assertEquals(2, publication.spine.size)
    }

    @Test
    fun keepsSafeLayoutCssWhileRemovingThemeAndNetworkOverrides() {
        val source = temporaryFolder.newFile("styled.epub").toPath()
        val styledChapter = """
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head>
                <title>Styled</title>
                <link rel="stylesheet" href="book.css"/>
              </head>
              <body><p style="line-height: 1.5; color: red">Theme-safe text.</p></body>
            </html>
        """
        val stylesheet = """
            p { text-align: center; color: red; background: url(https://example.com/a.png); }
            body { font-family: SecretFont; position: fixed; }
        """
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to styledChapter,
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "More text."),
                "EPUB/book.css" to stylesheet,
            ),
        )

        val html = renderFirstChapter(source, "styled-render-library")

        assertTrue(html.contains("line-height:1.5"))
        assertTrue(html.contains(".focusaide-publication p{text-align:center}"))
        assertFalse(html.contains("color"))
        assertFalse(html.contains("background"))
        assertFalse(html.contains("font-family"))
        assertFalse(html.contains("position"))
        assertFalse(html.contains("https://"))
    }

    @Test
    fun repeatedImageReferencesCannotAmplifyRenderedHtmlPastTheImageBudget() {
        val source = temporaryFolder.newFile("repeated-image.epub").toPath()
        val repeatedImages = "<p>Safe image budget</p>" + "<img src=\"cover.png\"/>".repeat(4)
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Images", repeatedImages),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "More text."),
                "EPUB/cover.png" to TINY_PNG,
            ),
        )
        val limits = PublicationImportLimits(maximumEmbeddedImageTotalBytes = 150)
        val dataDirectory = temporaryFolder.newFolder("repeated-image-library").toPath()

        val html = SqliteManagedLibrary.open(
            dataDirectory,
            EpubPublicationImporter(limits),
            limits,
        ).use { library ->
            val imported = library.importBook(source) as ImportResult.Imported
            val document = library.document(imported.book.id) ?: error("Missing imported document")
            document.richHtml(document.spine.first().id)?.value ?: error("Missing rendered chapter")
        }

        assertEquals(1, "data:image/png;base64,".toRegex().findAll(html).count())
    }

    @Test
    fun multipleImagesCannotExceedTheAggregateDecodedPixelBudget() {
        val source = temporaryFolder.newFile("decoded-pixel-budget.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter(
                    "Images",
                    "<p>Bounded decoded images</p><img src=\"first.png\"/><img src=\"second.png\"/>",
                ),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "More text."),
                "EPUB/first.png" to pngWithDimensions(100, 100),
                "EPUB/second.png" to pngWithDimensions(100, 100),
            ),
        )
        val limits = PublicationImportLimits(
            maximumEmbeddedImagePixels = 20_000,
            maximumEmbeddedImageTotalPixels = 15_000,
        )
        val dataDirectory = temporaryFolder.newFolder("decoded-pixel-library").toPath()

        val html = SqliteManagedLibrary.open(
            dataDirectory,
            EpubPublicationImporter(limits),
            limits,
        ).use { library ->
            val imported = library.importBook(source) as ImportResult.Imported
            val document = library.document(imported.book.id) ?: error("Missing imported document")
            document.richHtml(document.spine.first().id)?.value ?: error("Missing rendered chapter")
        }

        assertEquals(1, "data:image/png;base64,".toRegex().findAll(html).count())
    }

    @Test
    fun rejectsInvalidAndApngImagesWhileRetainingSafeGifAnimation() {
        val source = temporaryFolder.newFile("unsafe-raster-images.epub").toPath()
        val imageMarkup = """
            <p>Static and safely bounded animated GIFs are rendered.</p>
            <img src="static.gif"/>
            <img src="animated.gif"/>
            <img src="animated.png"/>
            <img src="invalid-header.png"/>
        """.trimIndent()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Images", imageMarkup),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "More text."),
                "EPUB/static.gif" to STATIC_GIF,
                "EPUB/animated.gif" to ANIMATED_GIF,
                "EPUB/animated.png" to APNG_MARKED_PNG,
                "EPUB/invalid-header.png" to INVALID_IHDR_PNG,
            ),
        )

        val html = renderFirstChapter(source, "unsafe-raster-library")

        assertEquals(2, "data:image/gif;base64,".toRegex().findAll(html).count())
        assertFalse(html.contains("data:image/png;base64,"))
    }

    @Test
    fun rejectsFixedLayoutPublications() {
        val source = temporaryFolder.newFile("fixed-layout.epub").toPath()
        val fixedPackage = EPUB3_PACKAGE.replace(
            "</metadata>",
            "<meta property=\"rendition:layout\">pre-paginated</meta></metadata>",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to fixedPackage,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Safe."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("fixed-layout-unsupported", error.code)
    }

    @Test
    fun allowsEmptyEncryptionMetadata() {
        val source = temporaryFolder.newFile("empty-encryption.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to "<encryption/>",
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)

        assertEquals("FocusAide Guide", publication.title)
        assertEquals(listOf("intro", "deep-dive"), publication.spine.map { it.id.value })
    }

    @Test
    fun allowsStandardFontObfuscationDeclarations() {
        val algorithms = listOf(
            "idpf" to "http://www.idpf.org/2008/embedding",
            "adobe" to "http://ns.adobe.com/pdf/enc#RC",
        )
        algorithms.forEach { (name, algorithm) ->
            val source = temporaryFolder.newFile("$name-font-obfuscation.epub").toPath()
            val packageWithFont = EPUB3_PACKAGE.replace(
                "</manifest>",
                "<item id=\"reader-font\" href=\"fonts/reader.otf\" media-type=\"application/vnd.ms-opentype\"/></manifest>",
            )
            writeEpub(
                source,
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to CONTAINER,
                    "META-INF/encryption.xml" to encryptionDocument(algorithm, "EPUB/fonts/reader.otf"),
                    "EPUB/package.opf" to packageWithFont,
                    "EPUB/nav.xhtml" to EPUB3_NAV,
                    "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                    "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
                    "EPUB/fonts/reader.otf" to byteArrayOf(1, 2, 3, 4),
                ),
            )

            val publication = EpubPublicationImporter().importPublication(source)

            assertEquals("Unexpected result for $name obfuscation", 2, publication.spine.size)
        }
    }

    @Test
    fun allowsObfuscatedFontsIdentifiedByManifestMediaType() {
        val source = temporaryFolder.newFile("manifest-font-obfuscation.epub").toPath()
        val packageWithFont = EPUB3_PACKAGE.replace(
            "</manifest>",
            "<item id=\"reader-font\" href=\"fonts/reader\" media-type=\"font/woff2\"/></manifest>",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to encryptionDocument(
                    "http://www.idpf.org/2008/embedding",
                    "EPUB/fonts/reader",
                ),
                "EPUB/package.opf" to packageWithFont,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
                "EPUB/fonts/reader" to byteArrayOf(1, 2, 3, 4),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)

        assertEquals(2, publication.spine.size)
    }

    @Test
    fun rejectsContentEncryptionEvenWhenItUsesAFontObfuscationAlgorithm() {
        val source = temporaryFolder.newFile("encrypted-content.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to encryptionDocument(
                    "http://www.idpf.org/2008/embedding",
                    "EPUB/intro.xhtml",
                ),
                "EPUB/package.opf" to EPUB3_PACKAGE,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Encrypted content."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("drm-unsupported", error.code)
    }

    @Test
    fun rejectsUnknownEncryptionAlgorithmsForFontResources() {
        val source = temporaryFolder.newFile("unknown-font-encryption.epub").toPath()
        val packageWithFont = EPUB3_PACKAGE.replace(
            "</manifest>",
            "<item id=\"reader-font\" href=\"fonts/reader.otf\" media-type=\"application/vnd.ms-opentype\"/></manifest>",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to encryptionDocument(
                    "https://example.com/encryption",
                    "EPUB/fonts/reader.otf",
                ),
                "EPUB/package.opf" to packageWithFont,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
                "EPUB/fonts/reader.otf" to byteArrayOf(1, 2, 3, 4),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("drm-unsupported", error.code)
    }

    @Test
    fun rejectsContentDisguisedWithAFontExtension() {
        val source = temporaryFolder.newFile("disguised-font.epub").toPath()
        val packageWithDisguisedChapter = EPUB3_PACKAGE.replace(
            "href=\"intro.xhtml\" media-type=\"application/xhtml+xml\"",
            "href=\"intro.otf\" media-type=\"application/xhtml+xml\"",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to encryptionDocument(
                    "http://www.idpf.org/2008/embedding",
                    "EPUB/intro.otf",
                ),
                "EPUB/package.opf" to packageWithDisguisedChapter,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.otf" to chapter("Introduction", "Disguised content."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("drm-unsupported", error.code)
    }

    @Test
    fun rejectsObfuscationDeclarationsForMissingFontResources() {
        val source = temporaryFolder.newFile("missing-obfuscated-font.epub").toPath()
        val packageWithMissingFont = EPUB3_PACKAGE.replace(
            "</manifest>",
            "<item id=\"reader-font\" href=\"fonts/missing.otf\" media-type=\"application/vnd.ms-opentype\"/></manifest>",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "META-INF/encryption.xml" to encryptionDocument(
                    "http://ns.adobe.com/pdf/enc#RC",
                    "EPUB/fonts/missing.otf",
                ),
                "EPUB/package.opf" to packageWithMissingFont,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Safe."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also safe."),
            ),
        )

        val error = assertThrows(PublicationImportException::class.java) {
            EpubPublicationImporter().importPublication(source)
        }

        assertEquals("drm-unsupported", error.code)
    }

    @Test
    fun toleratesIncorrectXhtmlMediaTypesAndReportsAWarning() {
        val source = temporaryFolder.newFile("wrong-media-type.epub").toPath()
        val packageWithWrongMediaTypes = EPUB3_PACKAGE.replace(
            "media-type=\"application/xhtml+xml\"",
            "media-type=\"application/octet-stream\"",
        )
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to CONTAINER,
                "EPUB/package.opf" to packageWithWrongMediaTypes,
                "EPUB/nav.xhtml" to EPUB3_NAV,
                "EPUB/intro.xhtml" to chapter("Introduction", "Readable despite bad metadata."),
                "EPUB/deep-dive.xhtml" to chapter("Deep Dive", "Also readable."),
            ),
        )

        val publication = EpubPublicationImporter().importPublication(source)

        assertEquals(2, publication.spine.size)
        assertTrue(publication.warnings.any { it.contains("media type", ignoreCase = true) })
    }

    @Test
    fun enforcesConfiguredArchiveEntryQuotaBeforeParsing() {
        val source = temporaryFolder.newFile("too-many-entries.epub").toPath()
        writeEpub(
            source,
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "one" to "1",
                "two" to "2",
            ),
        )
        val importer = EpubPublicationImporter(PublicationImportLimits(maximumEntries = 2))

        val error = assertThrows(PublicationImportException::class.java) {
            importer.importPublication(source)
        }

        assertEquals("entry-count-limit", error.code)
    }

    private fun renderFirstChapter(source: Path, directoryName: String): String {
        val dataDirectory = temporaryFolder.newFolder(directoryName).toPath()
        return SqliteManagedLibrary.open(dataDirectory).use { library ->
            val imported = library.importBook(source) as ImportResult.Imported
            val document = library.document(imported.book.id) ?: error("Missing imported document")
            document.richHtml(document.spine.first().id)?.value ?: error("Missing rendered chapter")
        }
    }
}

private const val CONTAINER = """
    <?xml version="1.0" encoding="UTF-8"?>
    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
      <rootfiles>
        <rootfile full-path="EPUB/package.opf" media-type="application/oebps-package+xml"/>
      </rootfiles>
    </container>
"""

private const val EPUB3_PACKAGE = """
    <?xml version="1.0" encoding="UTF-8"?>
    <package version="3.0" unique-identifier="book-id" xmlns="http://www.idpf.org/2007/opf">
      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
        <dc:identifier id="book-id">urn:uuid:focusaide-test</dc:identifier>
        <dc:title>FocusAide Guide</dc:title>
        <dc:creator>Example Author</dc:creator>
        <dc:language>en</dc:language>
      </metadata>
      <manifest>
        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
        <item id="intro" href="intro.xhtml" media-type="application/xhtml+xml"/>
        <item id="deep-dive" href="deep-dive.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine>
        <itemref idref="intro"/>
        <itemref idref="deep-dive"/>
      </spine>
    </package>
"""

private const val EPUB3_NAV = """
    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
      <body>
        <nav epub:type="toc">
          <ol>
            <li>
              <a href="intro.xhtml">Start</a>
              <ol><li><a href="deep-dive.xhtml#details">Details</a></li></ol>
            </li>
          </ol>
        </nav>
      </body>
    </html>
"""

private const val EPUB2_PACKAGE = """
    <?xml version="1.0" encoding="UTF-8"?>
    <package version="2.0" unique-identifier="book-id" xmlns="http://www.idpf.org/2007/opf">
      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
        <dc:identifier id="book-id">urn:uuid:legacy-test</dc:identifier>
        <dc:title>Legacy Book</dc:title>
      </metadata>
      <manifest>
        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
        <item id="legacy" href="legacy.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine toc="ncx"><itemref idref="legacy"/></spine>
    </package>
"""

private const val EPUB2_NCX = """
    <?xml version="1.0" encoding="UTF-8"?>
    <!DOCTYPE ncx PUBLIC "-//NISO//DTD ncx 2005-1//EN" "http://www.daisy.org/z3986/2005/ncx-2005-1.dtd">
    <ncx version="2005-1" xmlns="http://www.daisy.org/z3986/2005/ncx/">
      <navMap>
        <navPoint id="legacy">
          <navLabel><text>Legacy chapter</text></navLabel>
          <content src="legacy.xhtml"/>
        </navPoint>
      </navMap>
    </ncx>
"""

private fun chapter(title: String, text: String): String = """
    <html xmlns="http://www.w3.org/1999/xhtml">
      <head><title>$title</title></head>
      <body><p>$text</p></body>
    </html>
"""

private fun encryptionDocument(algorithm: String, resource: String): String = """
    <?xml version="1.0" encoding="UTF-8"?>
    <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
      <enc:EncryptedData>
        <enc:EncryptionMethod Algorithm="$algorithm"/>
        <enc:CipherData>
          <enc:CipherReference URI="$resource"/>
        </enc:CipherData>
      </enc:EncryptedData>
    </encryption>
"""

private data class ExcessivelyNestedXmlFixture(
    val name: String,
    val container: String,
    val packageDocument: String,
    val navigationPath: String,
    val navigationDocument: String,
    val chapterPath: String,
)

private fun String.withNestedWrappers(
    openingMarker: String,
    closingMarker: String,
    count: Int = 300,
): String {
    val wrappers = "<wrapper>".repeat(count)
    val closingWrappers = "</wrapper>".repeat(count)
    return replace(openingMarker, wrappers + openingMarker)
        .replace(closingMarker, closingMarker + closingWrappers)
}

private fun writeEpub(path: Path, entries: Map<String, *>) {
    ZipOutputStream(Files.newOutputStream(path)).use { zip ->
        entries.forEach { (name, value) ->
            if (name == "mimetype") {
                zip.writeStored(name, value as String)
            } else {
                zip.putNextEntry(ZipEntry(name))
                val bytes = when (value) {
                    is String -> value.trimIndent().toByteArray(StandardCharsets.UTF_8)
                    is ByteArray -> value
                    else -> error("Unsupported EPUB fixture entry")
                }
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }
}

private val TINY_PNG: ByteArray = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
)

private val STATIC_GIF: ByteArray = Base64.getDecoder().decode(
    "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
)

private val ANIMATED_GIF: ByteArray = run {
    val imageStart = STATIC_GIF.indexOfFirst { it == 0x2C.toByte() }
    val trailer = STATIC_GIF.indexOfLast { it == 0x3B.toByte() }
    STATIC_GIF.copyOfRange(0, trailer) +
        STATIC_GIF.copyOfRange(imageStart, trailer) +
        byteArrayOf(0x3B)
}

private val APNG_MARKED_PNG: ByteArray = run {
    val animationControl = pngChunk("acTL", intBigEndian(1) + intBigEndian(0))
    TINY_PNG.copyOfRange(0, 33) + animationControl + TINY_PNG.copyOfRange(33, TINY_PNG.size)
}

private val INVALID_IHDR_PNG: ByteArray = TINY_PNG.copyOf().apply {
    "JHDR".toByteArray(StandardCharsets.US_ASCII).copyInto(this, destinationOffset = 12)
}

private fun pngWithDimensions(width: Int, height: Int): ByteArray = TINY_PNG.copyOf().apply {
    intBigEndian(width).copyInto(this, destinationOffset = 16)
    intBigEndian(height).copyInto(this, destinationOffset = 20)
}

private fun pngChunk(type: String, data: ByteArray): ByteArray {
    val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
    val crc = CRC32().apply {
        update(typeBytes)
        update(data)
    }
    return intBigEndian(data.size) + typeBytes + data + intBigEndian(crc.value)
}

private fun intBigEndian(value: Number): ByteArray {
    val integer = value.toLong()
    return byteArrayOf(
        (integer ushr 24).toByte(),
        (integer ushr 16).toByte(),
        (integer ushr 8).toByte(),
        integer.toByte(),
    )
}

private fun ZipOutputStream.writeStored(name: String, value: String) {
    val bytes = value.toByteArray(StandardCharsets.US_ASCII)
    val crc = CRC32().apply { update(bytes) }
    putNextEntry(
        ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        },
    )
    write(bytes)
    closeEntry()
}
