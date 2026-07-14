package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.SpineItemId
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

data class TextEncodingCandidate(
    val encoding: String,
    val sample: String,
)

data class TextEncodingPreview(
    val detectedEncoding: String,
    val requiresConfirmation: Boolean,
    val candidates: List<TextEncodingCandidate>,
)

class TxtPublicationImporter(
    private val limits: PublicationImportLimits = PublicationImportLimits(),
) : PublicationImporter {
    override fun supports(source: Path): Boolean = source.fileName?.toString().orEmpty().endsWith(".txt", ignoreCase = true)

    override fun importPublication(source: Path): ImportedPublication =
        importPublication(source, CancellationProbe.NONE, textEncodingOverride = null)

    override fun importPublication(
        source: Path,
        cancellationProbe: CancellationProbe,
        textEncodingOverride: String?,
    ): ImportedPublication {
        cancellationProbe.checkCanceled()
        val bytes = readSource(source, cancellationProbe)
        cancellationProbe.checkCanceled()
        val decoded = decode(bytes, textEncodingOverride)
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (decoded.isBlank() || decoded.looksBinary()) {
            throw PublicationImportException("empty-publication", "The text publication has no readable content")
        }
        val paragraphs = decoded
            .split(PARAGRAPH_BREAK)
            .onEach { cancellationProbe.checkCanceled() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (paragraphs.isEmpty()) {
            throw PublicationImportException("empty-publication", "The text publication has no readable content")
        }
        val plainText = paragraphs.joinToString("\n\n")
        val html = paragraphs.joinToString(separator = "") { paragraph ->
            "<p>" + paragraph.escapeHtml().replace("\n", "<br>") + "</p>"
        }
        val title = source.fileName.toString().substringBeforeLast('.').ifBlank { "Text publication" }
        return ImportedPublication(
            title = title,
            author = null,
            format = BookFormat.TXT,
            spine = listOf(
                SpineItem(
                    id = SpineItemId("text"),
                    title = title,
                    plainText = plainText,
                    sanitizedHtml = SanitizedHtml(html),
                ),
            ),
            tableOfContents = emptyList(),
        )
    }

    fun preview(
        source: Path,
        cancellationProbe: CancellationProbe = CancellationProbe.NONE,
    ): TextEncodingPreview {
        val previewSource = readPreviewSource(source, cancellationProbe)
        val bytes = previewSource.bytes
        cancellationProbe.checkCanceled()
        val decodedCandidates = SUPPORTED_ENCODINGS.mapNotNull { (name, charset) ->
            val payload = bytes.withoutBomFor(charset)
            val decoded = runCatching {
                if (previewSource.truncated) {
                    decodeTruncatedPreview(payload, charset)
                } else {
                    decodeStrict(payload, charset)
                }
            }.getOrNull()
                ?.takeUnless { it.isBlank() || it.looksBinary() }
                ?: return@mapNotNull null
            DecodedTextCandidate(name, decoded)
        }
        if (decodedCandidates.isEmpty()) {
            throw PublicationImportException(
                "unsupported-text-encoding",
                "The text encoding could not be determined",
            )
        }

        val bomEncoding = when {
            bytes.startsWith(UTF8_BOM) -> "UTF-8"
            bytes.startsWith(UTF16_LE_BOM) -> "UTF-16LE"
            bytes.startsWith(UTF16_BE_BOM) -> "UTF-16BE"
            else -> null
        }
        val utf8Text = decodedCandidates.firstOrNull { it.encoding == "UTF-8" }?.text
        val gb18030Text = decodedCandidates.firstOrNull { it.encoding == "GB18030" }?.text
        val ambiguousUtf8AndGb18030 = bomEncoding == null && when {
            previewSource.truncated && utf8Text != null && gb18030Text != null ->
                hasFullFileUtf8AndGb18030Ambiguity(source, cancellationProbe)
            else -> requiresEncodingConfirmation(
                utf8Text,
                gb18030Text,
                String::isReadableTextCandidate,
                String::equals,
            )
        }
        val readableUtf8 = utf8Text != null
        val detected = bomEncoding ?: when {
            readableUtf8 -> "UTF-8"
            bytes.looksLikeUtf16(littleEndian = true) && decodedCandidates.any { it.encoding == "UTF-16LE" } -> "UTF-16LE"
            bytes.looksLikeUtf16(littleEndian = false) && decodedCandidates.any { it.encoding == "UTF-16BE" } -> "UTF-16BE"
            decodedCandidates.any { it.encoding == "GB18030" } -> "GB18030"
            else -> decodedCandidates.first().encoding
        }
        val candidates = decodedCandidates.map { candidate ->
            TextEncodingCandidate(candidate.encoding, candidate.text.normalizedPreview())
        }
        return TextEncodingPreview(
            detectedEncoding = detected,
            requiresConfirmation = bomEncoding == null && (!readableUtf8 || ambiguousUtf8AndGb18030),
            candidates = candidates.sortedBy { if (it.encoding == detected) 0 else 1 },
        )
    }

    private fun readSource(source: Path, cancellationProbe: CancellationProbe): ByteArray {
        if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
            throw PublicationImportException("source-unavailable", "The text publication is unavailable")
        }
        try {
            if (Files.size(source) > limits.maximumSourceBytes) {
                throw PublicationImportException("source-too-large", "The publication exceeds the 200 MiB safety limit")
            }
            Files.newInputStream(source).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    cancellationProbe.checkCanceled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > limits.maximumSourceBytes) {
                        throw PublicationImportException("source-too-large", "The publication exceeds the 200 MiB safety limit")
                    }
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            }
        } catch (error: PublicationImportException) {
            throw error
        } catch (error: IOException) {
            throw PublicationImportException("source-unavailable", "The text publication could not be read", error)
        }
    }

    private fun readPreviewSource(source: Path, cancellationProbe: CancellationProbe): PreviewSource {
        if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
            throw PublicationImportException("source-unavailable", "The text publication is unavailable")
        }
        try {
            if (Files.size(source) > limits.maximumSourceBytes) {
                throw PublicationImportException("source-too-large", "The publication exceeds the 200 MiB safety limit")
            }
            Files.newInputStream(source).use { input ->
                val previewLimit = MAX_PREVIEW_BYTES + MAX_ENCODING_BOUNDARY_BYTES
                val output = ByteArrayOutputStream(previewLimit)
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (output.size() < previewLimit) {
                    cancellationProbe.checkCanceled()
                    val count = input.read(buffer, 0, minOf(buffer.size, previewLimit - output.size()))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                cancellationProbe.checkCanceled()
                val truncated = output.size() == previewLimit && input.read() >= 0
                return PreviewSource(output.toByteArray(), truncated)
            }
        } catch (error: PublicationImportException) {
            throw error
        } catch (error: IOException) {
            throw PublicationImportException("source-unavailable", "The text publication could not be read", error)
        }
    }

    private fun decode(bytes: ByteArray, requestedEncoding: String?): String {
        requestedEncoding?.let { name ->
            val charset = SUPPORTED_ENCODINGS.entries.firstOrNull { (supportedName, _) ->
                supportedName.equals(name.trim(), ignoreCase = true)
            }?.value ?: throw PublicationImportException(
                "unsupported-text-encoding",
                "The selected text encoding is unsupported",
            )
            val payload = bytes.withoutBomFor(charset)
            return try {
                decodeStrict(payload, charset)
            } catch (error: CharacterCodingException) {
                throw PublicationImportException(
                    "unsupported-text-encoding",
                    "The text could not be decoded with the selected encoding",
                    error,
                )
            }
        }
        return try {
            when {
                bytes.startsWith(UTF8_BOM) ->
                    decodeStrict(bytes.copyOfRange(UTF8_BOM.size, bytes.size), StandardCharsets.UTF_8)
                bytes.startsWith(UTF16_LE_BOM) ->
                    decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16LE)
                bytes.startsWith(UTF16_BE_BOM) ->
                    decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16BE)
                else -> decodeWithoutBom(bytes)
            }
        } catch (error: CharacterCodingException) {
            throw PublicationImportException("unsupported-text-encoding", "The text encoding could not be determined", error)
        }
    }

    private fun decodeWithoutBom(bytes: ByteArray): String {
        val utf8 = decodeStrictOrNull(bytes, StandardCharsets.UTF_8)
        val gb18030 = decodeStrictOrNull(bytes, SUPPORTED_ENCODINGS.getValue("GB18030"))
        if (requiresEncodingConfirmation(utf8, gb18030, String::isReadableTextCandidate, String::equals)) {
            throw PublicationImportException(
                "text-encoding-confirmation-required",
                "The text encoding must be confirmed before importing",
            )
        }
        return utf8 ?: gb18030 ?: throw CharacterCodingException()
    }

    private fun hasFullFileUtf8AndGb18030Ambiguity(
        source: Path,
        cancellationProbe: CancellationProbe,
    ): Boolean {
        val utf8 = inspectDecodedFile(source, StandardCharsets.UTF_8, cancellationProbe)
        val gb18030 = inspectDecodedFile(source, SUPPORTED_ENCODINGS.getValue("GB18030"), cancellationProbe)
        return requiresEncodingConfirmation(
            utf8,
            gb18030,
            DecodedFileInspection::isReadable,
            { first, second -> first.fingerprint == second.fingerprint },
        )
    }

    private fun inspectDecodedFile(
        source: Path,
        charset: Charset,
        cancellationProbe: CancellationProbe,
    ): DecodedFileInspection? = try {
        if (Files.size(source) > limits.maximumSourceBytes) {
            throw PublicationImportException("source-too-large", "The publication exceeds the 200 MiB safety limit")
        }
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        Files.newInputStream(source).use { input ->
            InputStreamReader(input, decoder).use { reader ->
                val digest = MessageDigest.getInstance("SHA-256")
                val characters = CharArray(DEFAULT_BUFFER_SIZE)
                val digestBytes = ByteArray(characters.size * 2)
                var characterCount = 0L
                var suspiciousCount = 0L
                var containsNull = false
                var containsNonWhitespace = false
                while (true) {
                    cancellationProbe.checkCanceled()
                    val count = reader.read(characters)
                    if (count < 0) break
                    for (index in 0 until count) {
                        val character = characters[index]
                        characterCount += 1
                        if (character == '\u0000') containsNull = true
                        if (!character.isWhitespace()) containsNonWhitespace = true
                        if (character.code < 0x20 && character != '\n' && character != '\t') {
                            suspiciousCount += 1
                        }
                        digestBytes[index * 2] = (character.code ushr 8).toByte()
                        digestBytes[index * 2 + 1] = character.code.toByte()
                    }
                    digest.update(digestBytes, 0, count * 2)
                }
                DecodedFileInspection(
                    fingerprint = digest.digest().joinToString(separator = "") { "%02x".format(it) },
                    characterCount = characterCount,
                    suspiciousCount = suspiciousCount,
                    containsNull = containsNull,
                    containsNonWhitespace = containsNonWhitespace,
                )
            }
        }
    } catch (_: CharacterCodingException) {
        null
    } catch (error: PublicationImportException) {
        throw error
    } catch (error: IOException) {
        throw PublicationImportException("source-unavailable", "The text publication could not be read", error)
    }

    private fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? = try {
        decodeStrict(bytes, charset)
    } catch (_: CharacterCodingException) {
        null
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

    private fun decodeTruncatedPreview(bytes: ByteArray, charset: Charset): String {
        val shortestCandidate = (bytes.size - MAX_ENCODING_BOUNDARY_BYTES).coerceAtLeast(0)
        for (endExclusive in bytes.size downTo shortestCandidate) {
            try {
                return decodeStrict(bytes.copyOf(endExclusive), charset)
            } catch (_: CharacterCodingException) {
                // A bounded preview can end inside one multibyte character. Only trim that final boundary.
            }
        }
        throw CharacterCodingException()
    }

    companion object {
        private val PARAGRAPH_BREAK = Regex("\\n[\\t ]*\\n+")
        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val UTF16_LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        private val UTF16_BE_BOM = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        private val SUPPORTED_ENCODINGS = linkedMapOf(
            "UTF-8" to StandardCharsets.UTF_8,
            "UTF-16LE" to StandardCharsets.UTF_16LE,
            "UTF-16BE" to StandardCharsets.UTF_16BE,
            "GB18030" to Charset.forName("GB18030"),
        )
        private const val MAX_PREVIEW_BYTES = 64 * 1024
        private const val MAX_ENCODING_BOUNDARY_BYTES = 4
    }
}

private data class PreviewSource(
    val bytes: ByteArray,
    val truncated: Boolean,
)

private data class DecodedTextCandidate(
    val encoding: String,
    val text: String,
)

private data class DecodedFileInspection(
    val fingerprint: String,
    val characterCount: Long,
    val suspiciousCount: Long,
    val containsNull: Boolean,
    val containsNonWhitespace: Boolean,
) {
    fun isReadable(): Boolean =
        containsNonWhitespace &&
            !containsNull &&
            suspiciousCount <= maxOf(2L, characterCount / 100)
}

private fun <T> requiresEncodingConfirmation(
    utf8: T?,
    gb18030: T?,
    isReadable: (T) -> Boolean,
    hasSameContent: (T, T) -> Boolean,
): Boolean =
    utf8 != null &&
        gb18030 != null &&
        isReadable(utf8) &&
        isReadable(gb18030) &&
        !hasSameContent(utf8, gb18030)

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.withoutBomFor(charset: Charset): ByteArray = when {
    charset == StandardCharsets.UTF_8 && startsWith(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())) ->
        copyOfRange(3, size)
    charset == StandardCharsets.UTF_16LE && startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) ->
        copyOfRange(2, size)
    charset == StandardCharsets.UTF_16BE && startsWith(byteArrayOf(0xFE.toByte(), 0xFF.toByte())) ->
        copyOfRange(2, size)
    else -> this
}

private fun String.looksBinary(): Boolean {
    if ('\u0000' in this) return true
    val suspicious = count { character ->
        character.code < 0x20 && character !in setOf('\n', '\t')
    }
    return suspicious > maxOf(2, length / 100)
}

private fun String.isReadableTextCandidate(): Boolean = isNotBlank() && !looksBinary()

private fun ByteArray.looksLikeUtf16(littleEndian: Boolean): Boolean {
    if (size < 4 || size % 2 != 0) return false
    val zeroIndex = if (littleEndian) 1 else 0
    val pairs = size / 2
    val zeroes = (zeroIndex until size step 2).count { this[it] == 0.toByte() }
    return zeroes * 5 >= pairs
}

private fun String.normalizedPreview(): String {
    val normalized = replace("\r\n", "\n").replace('\r', '\n').trim()
    val count = normalized.codePointCount(0, normalized.length)
    if (count <= 2_000) return normalized
    return normalized.substring(0, normalized.offsetByCodePoints(0, 2_000)) + "..."
}

private fun String.escapeHtml(): String = buildString(length) {
    this@escapeHtml.forEach { character ->
        append(
            when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> character
            },
        )
    }
}
