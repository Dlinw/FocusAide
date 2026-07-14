package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.CancellationProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.charset.Charset
import java.nio.file.Files

class TxtPublicationImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun importsUtf8TextAsEscapedParagraphHtml() {
        val source = temporaryFolder.newFile("Kotlin Notes.TXT").toPath()
        Files.writeString(
            source,
            "First <paragraph> & notes.\r\n\r\nSecond line one.\r\nSecond line two.",
            StandardCharsets.UTF_8,
        )

        val importer: PublicationImporter = TxtPublicationImporter()
        assertTrue(importer.supports(source))
        val publication = importer.importPublication(source)

        assertEquals("Kotlin Notes", publication.title)
        assertEquals(null, publication.author)
        assertEquals(BookFormat.TXT, publication.format)
        assertEquals("text", publication.spine.single().id.value)
        assertEquals(
            "First <paragraph> & notes.\n\nSecond line one.\nSecond line two.",
            publication.spine.single().plainText,
        )
        val html = publication.spine.single().sanitizedHtml.value
        assertTrue(html.contains("<p>First &lt;paragraph&gt; &amp; notes.</p>"))
        assertTrue(html.contains("<p>Second line one.<br>Second line two.</p>"))
        assertFalse(html.contains("<paragraph>"))
    }

    @Test
    fun detectsBomUtf16AndGb18030Text() {
        val expected = "中文技术文档。"
        val cases = listOf(
            "utf16le.txt" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + expected.toByteArray(StandardCharsets.UTF_16LE)),
            "utf16be.txt" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + expected.toByteArray(StandardCharsets.UTF_16BE)),
            "gb18030.txt" to expected.toByteArray(Charset.forName("GB18030")),
        )

        cases.forEach { (name, bytes) ->
            val source = temporaryFolder.newFile(name).toPath()
            Files.write(source, bytes)

            val publication = PublicationImporters.default().importPublication(source)

            assertEquals(name, expected, publication.spine.single().plainText)
        }
    }

    @Test
    fun previewsLowConfidenceTextAndImportsWithTheSelectedEncoding() {
        val expected = "无 BOM 的技术文档。"
        val source = temporaryFolder.newFile("utf16-without-bom.txt").toPath()
        Files.write(source, expected.toByteArray(StandardCharsets.UTF_16LE))
        val importer = TxtPublicationImporter()

        val preview = importer.preview(source, CancellationProbe.NONE)

        assertTrue(preview.requiresConfirmation)
        assertEquals("UTF-16LE", preview.detectedEncoding)
        assertEquals(
            expected,
            preview.candidates.first { it.encoding == "UTF-16LE" }.sample,
        )

        val publication = importer.importPublication(
            source = source,
            cancellationProbe = CancellationProbe.NONE,
            textEncodingOverride = "UTF-16LE",
        )
        assertEquals(expected, publication.spine.single().plainText)
    }

    @Test
    fun requiresConfirmationWhenUtf8AndGb18030DecodeTheSameBytesDifferently() {
        val source = temporaryFolder.newFile("ambiguous-gb18030.txt").toPath()
        Files.write(source, byteArrayOf(0xC2.toByte(), 0xA1.toByte()))
        val importer = TxtPublicationImporter()

        val preview = importer.preview(source)

        assertTrue(preview.requiresConfirmation)
        assertEquals("¡", preview.candidates.single { it.encoding == "UTF-8" }.sample)
        assertEquals("隆", preview.candidates.single { it.encoding == "GB18030" }.sample)

        val error = assertThrows(PublicationImportException::class.java) {
            importer.importPublication(source)
        }
        assertEquals("text-encoding-confirmation-required", error.code)

        val publication = importer.importPublication(
            source = source,
            textEncodingOverride = "GB18030",
            cancellationProbe = CancellationProbe.NONE,
        )
        assertEquals("隆", publication.spine.single().plainText)
    }

    @Test
    fun scansTheWholeFileForAmbiguityBeyondTheBoundedPreview() {
        val source = temporaryFolder.newFile("late-ambiguity.txt").toPath()
        val asciiPrefix = ByteArray(64 * 1024 + 4) { 'a'.code.toByte() }
        Files.write(source, asciiPrefix + byteArrayOf(0xC2.toByte(), 0xA1.toByte()))
        val importer = TxtPublicationImporter()

        val preview = importer.preview(source)

        assertTrue(preview.requiresConfirmation)
        val error = assertThrows(PublicationImportException::class.java) {
            importer.importPublication(source)
        }
        assertEquals("text-encoding-confirmation-required", error.code)
        val imported = importer.importPublication(
            source = source,
            cancellationProbe = CancellationProbe.NONE,
            textEncodingOverride = "GB18030",
        )
        assertTrue(imported.spine.single().plainText.endsWith("隆"))
    }

    @Test
    fun doesNotPromptWhenUtf8AndGb18030DecodeToTheSameAsciiText() {
        val source = temporaryFolder.newFile("ascii.txt").toPath()
        Files.writeString(source, "Plain ASCII notes.", StandardCharsets.US_ASCII)
        val importer = TxtPublicationImporter()

        val preview = importer.preview(source)

        assertFalse(preview.requiresConfirmation)
        assertEquals("UTF-8", preview.detectedEncoding)
        assertEquals("Plain ASCII notes.", importer.importPublication(source).spine.single().plainText)
    }

    @Test
    fun keepsUtf8HighConfidenceWhenGb18030CannotDecodeIt() {
        val expected = "中文技术文档。"
        val source = temporaryFolder.newFile("unambiguous-utf8.txt").toPath()
        Files.writeString(source, expected, StandardCharsets.UTF_8)
        val importer = TxtPublicationImporter()

        val preview = importer.preview(source)

        assertFalse(preview.requiresConfirmation)
        assertEquals("UTF-8", preview.detectedEncoding)
        assertEquals(expected, importer.importPublication(source).spine.single().plainText)
    }

    @Test
    fun previewDoesNotDiscardMultibyteEncodingAtTheSixtyFourKibibyteBoundary() {
        val cases = listOf(
            "UTF-8" to StandardCharsets.UTF_8,
            "GB18030" to Charset.forName("GB18030"),
        )
        val prefix = ByteArray(64 * 1024 - 1) { 'a'.code.toByte() }
        val suffix = ByteArray(64) { 'b'.code.toByte() }
        val importer = TxtPublicationImporter()

        cases.forEach { (encoding, charset) ->
            val source = temporaryFolder.newFile("boundary-${encoding.lowercase()}.txt").toPath()
            Files.write(source, prefix + "中".toByteArray(charset) + suffix)

            val preview = importer.preview(source)

            assertEquals(encoding, preview.detectedEncoding)
            assertTrue(preview.candidates.any { it.encoding == encoding })
        }
    }
}
