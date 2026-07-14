package com.dlin.focusaide.publication

import com.dlin.focusaide.domain.CancellationProbe
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal sealed interface PublicationReference {
    data class Local(val path: String, val fragment: String?) : PublicationReference
    data class External(val value: String) : PublicationReference
    data object Blocked : PublicationReference
}

internal class EpubArchive private constructor(
    private val zip: ZipFile,
    private val entries: LinkedHashMap<String, ZipEntry>,
    private val limits: PublicationImportLimits,
    private val cancellationProbe: CancellationProbe,
) : Closeable {
    private var expandedBytesRead = 0L

    val firstEntryPath: String? = entries.keys.firstOrNull()

    fun contains(path: String): Boolean = entries.containsKey(path)

    fun entryMethod(path: String): Int? = entries[path]?.method

    fun paths(): Set<String> = entries.keys

    fun read(path: String, maximumBytes: Long = limits.maximumEntryBytes): ByteArray {
        val entry = entries[path]
            ?: throw PublicationImportException("missing-resource", "The publication is missing a required resource")
        val entryLimit = minOf(maximumBytes, limits.maximumEntryBytes)
        try {
            zip.getInputStream(entry).use { input ->
                val output = ByteArrayOutputStream(minOf(entry.size.coerceAtLeast(0), 64 * 1024L).toInt())
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var entryBytes = 0L
                while (true) {
                    cancellationProbe.checkCanceled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    entryBytes += count
                    expandedBytesRead += count
                    if (entryBytes > entryLimit || expandedBytesRead > limits.maximumExpandedBytes) {
                        throw PublicationImportException(
                            "expanded-size-limit",
                            "The publication expands beyond the configured safety limit",
                        )
                    }
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            }
        } catch (error: PublicationImportException) {
            throw error
        } catch (error: IOException) {
            throw PublicationImportException("invalid-epub", "An EPUB resource could not be decompressed", error)
        }
    }

    fun resolve(baseFile: String, rawReference: String): PublicationReference {
        val reference = rawReference.trim()
        if (reference.isEmpty()) return PublicationReference.Local(baseFile, null)
        if (reference.startsWith("//")) return PublicationReference.External(reference)

        val scheme = SCHEME.find(reference)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        if (scheme != null) {
            return when (scheme) {
                "http", "https", "mailto" -> PublicationReference.External(reference)
                else -> PublicationReference.Blocked
            }
        }

        val withoutQuery = reference.substringBefore('?')
        val encodedPath = withoutQuery.substringBefore('#')
        val fragment = withoutQuery.substringAfter('#', missingDelimiterValue = "")
            .ifBlank { null }
            ?.let(::decodePercentEncodedPath)
        val decodedPath = decodePercentEncodedPath(encodedPath)
        if (decodedPath.indexOf('\u0000') >= 0 || decodedPath.contains('\\') || decodedPath.startsWith('/')) {
            throw unsafePath()
        }

        val segments = if (encodedPath.isEmpty()) {
            baseFile.split('/').toMutableList()
        } else {
            baseFile.substringBeforeLast('/', missingDelimiterValue = "")
                .split('/')
                .filter { it.isNotEmpty() }
                .toMutableList()
        }
        if (encodedPath.isNotEmpty()) {
            decodedPath.split('/').forEach { segment ->
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (segments.isEmpty()) throw unsafePath() else segments.removeAt(segments.lastIndex)
                    else -> {
                        if (segments.isEmpty() && DRIVE_PREFIX.matches(segment)) throw unsafePath()
                        segments += segment
                    }
                }
            }
        }
        if (segments.isEmpty()) throw unsafePath()
        return PublicationReference.Local(segments.joinToString("/"), fragment)
    }

    override fun close() = zip.close()

    companion object {
        private const val MINIMUM_RATIO_CHECK_BYTES = 1024L * 1024

        fun open(
            source: Path,
            limits: PublicationImportLimits,
            cancellationProbe: CancellationProbe = CancellationProbe.NONE,
        ): EpubArchive {
            cancellationProbe.checkCanceled()
            if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
                throw PublicationImportException("source-unavailable", "The publication file is unavailable")
            }
            val sourceSize = try {
                Files.size(source)
            } catch (error: IOException) {
                throw PublicationImportException("source-unavailable", "The publication file is unavailable", error)
            }
            if (sourceSize > limits.maximumSourceBytes) {
                throw PublicationImportException("source-too-large", "The publication exceeds the 200 MiB safety limit")
            }

            val zip = try {
                ZipFile(source.toFile(), StandardCharsets.UTF_8)
            } catch (error: ZipException) {
                throw PublicationImportException("invalid-epub", "The publication is not a valid EPUB archive", error)
            } catch (error: IllegalArgumentException) {
                throw PublicationImportException("invalid-epub", "The publication has invalid archive entry names", error)
            } catch (error: IOException) {
                throw PublicationImportException("source-unavailable", "The publication file could not be read", error)
            }

            try {
                val indexed = linkedMapOf<String, ZipEntry>()
                var declaredExpandedBytes = 0L
                var entryCount = 0
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) {
                    cancellationProbe.checkCanceled()
                    val entry = enumeration.nextElement()
                    entryCount += 1
                    if (entryCount > limits.maximumEntries) {
                        throw PublicationImportException("entry-count-limit", "The publication contains too many archive entries")
                    }
                    val path = validateEntryPath(entry.name, entry.isDirectory)
                    if (entry.isDirectory) continue
                    if (indexed.put(path, entry) != null) throw unsafePath()
                    if (entry.size >= 0) {
                        declaredExpandedBytes = Math.addExact(declaredExpandedBytes, entry.size)
                        if (entry.size > limits.maximumEntryBytes || declaredExpandedBytes > limits.maximumExpandedBytes) {
                            throw PublicationImportException(
                                "expanded-size-limit",
                                "The publication expands beyond the configured safety limit",
                            )
                        }
                        if (
                            entry.size >= MINIMUM_RATIO_CHECK_BYTES &&
                            (entry.compressedSize <= 0 || entry.size.toDouble() / entry.compressedSize > limits.maximumCompressionRatio)
                        ) {
                            throw PublicationImportException(
                                "compression-ratio-limit",
                                "The publication contains an unsafe compression ratio",
                            )
                        }
                    }
                }
                return EpubArchive(zip, indexed, limits, cancellationProbe)
            } catch (error: Throwable) {
                zip.close()
                when (error) {
                    is PublicationImportException -> throw error
                    is ArithmeticException -> throw PublicationImportException(
                        "expanded-size-limit",
                        "The publication expands beyond the configured safety limit",
                        error,
                    )
                    else -> throw error
                }
            }
        }

        private fun validateEntryPath(rawPath: String, directory: Boolean): String {
            val path = if (directory) rawPath.removeSuffix("/") else rawPath
            if (
                path.isBlank() ||
                path.startsWith('/') ||
                path.contains('\\') ||
                path.indexOf('\u0000') >= 0 ||
                path.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                DRIVE_PREFIX.matches(path.substringBefore('/'))
            ) {
                throw unsafePath()
            }
            return path
        }
    }
}

private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
private val DRIVE_PREFIX = Regex("^[A-Za-z]:.*")

private fun unsafePath() = PublicationImportException(
    "unsafe-archive-entry",
    "The publication contains an unsafe archive path",
)

private fun decodePercentEncodedPath(value: String): String {
    if ('%' !in value) return value
    val result = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        if (value[index] != '%') {
            result.append(value[index++])
            continue
        }
        val bytes = ByteArrayOutputStream()
        while (index < value.length && value[index] == '%') {
            if (index + 2 >= value.length) throw unsafePath()
            val octet = value.substring(index + 1, index + 3).toIntOrNull(16) ?: throw unsafePath()
            bytes.write(octet)
            index += 3
        }
        val decoded = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
        } catch (_: Exception) {
            throw unsafePath()
        }
        result.append(decoded)
    }
    return result.toString()
}
