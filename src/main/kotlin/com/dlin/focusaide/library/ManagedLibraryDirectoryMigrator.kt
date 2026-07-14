package com.dlin.focusaide.library

import com.dlin.focusaide.domain.CancellationProbe
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException

sealed interface LibraryDirectoryMigrationResult {
    val activeDirectory: Path

    data class Succeeded(
        override val activeDirectory: Path,
        val leftoverDirectory: Path? = null,
    ) : LibraryDirectoryMigrationResult

    data class ExistingLibraryConflict(
        override val activeDirectory: Path,
        val existingDirectory: Path,
    ) : LibraryDirectoryMigrationResult

    data class Failed(
        override val activeDirectory: Path,
        val code: String,
        val message: String,
    ) : LibraryDirectoryMigrationResult
}

/**
 * Moves a closed managed library without assuming the source and target use the same filesystem.
 * The source remains authoritative until a copied and validated staging library is promoted.
 */
class ManagedLibraryDirectoryMigrator private constructor(
    private val fileSystem: MigrationFileSystem,
) {
    fun migrate(
        activeDirectory: Path,
        requestedTargetDirectory: Path,
        cancellationProbe: CancellationProbe = CancellationProbe.NONE,
    ): LibraryDirectoryMigrationResult {
        cancellationProbe.checkCanceled()
        val source = activeDirectory.toAbsolutePath().normalize()
        val target = requestedTargetDirectory.toAbsolutePath().normalize()

        if (source == target) {
            return failure(source, "same-directory", "The target is already the active library directory")
        }
        if (source.startsWith(target) || target.startsWith(source)) {
            return failure(source, "overlapping-directories", "The source and target directories must not overlap")
        }

        val exclusiveLease = try {
            LibraryProcessLocks.tryAcquireExclusive(source)
        } catch (_: Exception) {
            return failure(source, "library-lock-failed", "Exclusive access to the active library could not be established")
        } ?: return failure(source, "library-in-use", "The active library is open in another IDEA process")

        val targetLease = try {
            LibraryProcessLocks.tryAcquireMigrationTarget(target)
        } catch (_: Exception) {
            exclusiveLease.close()
            return failure(source, "target-lock-failed", "Exclusive access to the target directory could not be established")
        } ?: run {
            exclusiveLease.close()
            return failure(source, "target-in-use", "Another migration is already using the target directory")
        }

        val migration = exclusiveLease.use {
            targetLease.use {
                migrateWithExclusiveAccess(source, target, cancellationProbe)
            }
        }
        if (migration !is LibraryDirectoryMigrationResult.Succeeded || migration.leftoverDirectory != null) {
            return migration
        }
        return try {
            fileSystem.deleteTree(source)
            migration
        } catch (_: Exception) {
            migration.copy(leftoverDirectory = source)
        }
    }

    private fun migrateWithExclusiveAccess(
        source: Path,
        target: Path,
        cancellationProbe: CancellationProbe,
    ): LibraryDirectoryMigrationResult {
        when (val recovery = recoverInterruptedMigration(target, cancellationProbe)) {
            MigrationIntentRecovery.None,
            MigrationIntentRecovery.RolledBack,
            -> Unit
            is MigrationIntentRecovery.Committed -> if (recovery.source == source) {
                return LibraryDirectoryMigrationResult.Succeeded(activeDirectory = target)
            }
            MigrationIntentRecovery.Blocked -> return failure(
                source,
                "migration-recovery-blocked",
                "An interrupted migration to the target directory could not be recovered safely",
            )
        }

        if (validateLibrary(source, cancellationProbe) !is LibraryValidation.Valid) {
            return failure(source, "source-invalid", "The active library could not be validated")
        }

        if (Files.exists(target)) {
            if (validateLibrary(target, cancellationProbe) is LibraryValidation.Valid) {
                return LibraryDirectoryMigrationResult.ExistingLibraryConflict(
                    activeDirectory = source,
                    existingDirectory = target,
                )
            }
            if (!Files.isDirectory(target) || !isEmptyDirectory(target)) {
                return failure(source, "target-not-empty", "The target directory is not empty")
            }
            try {
                Files.delete(target)
            } catch (_: Exception) {
                return failure(source, "target-in-use", "The target directory changed while migration was starting")
            }
        }

        val targetParent = target.parent
            ?: return failure(source, "target-unavailable", "The target directory has no writable parent")
        val targetName = target.fileName?.toString()
            ?: return failure(source, "target-unavailable", "The target directory is invalid")
        val nonce = UUID.randomUUID()
        val staging = targetParent.resolve(".$targetName.focusaide-staging-$nonce")
        val intent = MigrationIntent(source, target, staging, nonce)
        if (!writeMigrationIntent(intent)) {
            return failure(source, "migration-journal-failed", "The migration recovery journal could not be created")
        }
        var redirectCommitted = false

        try {
            cancellationProbe.checkCanceled()
            Files.createDirectories(targetParent)
            Files.createDirectory(staging)
            if (!writeMigrationOwnerMarker(staging, nonce)) {
                runCatching { Files.deleteIfExists(staging) }
                throw IOException("The migration staging directory could not be marked safely")
            }
            fileSystem.copyTree(source, staging, cancellationProbe)
            if (!isOwnedMigrationArtifact(staging, nonce)) {
                throw IOException("The migration staging owner marker changed while copying")
            }
            cancellationProbe.checkCanceled()
            if (validateLibrary(staging, cancellationProbe) !is LibraryValidation.Valid) {
                return failure(source, "copy-invalid", "The staged library failed validation")
            }

            cancellationProbe.checkCanceled()
            fileSystem.promote(staging, target)
            if (!isOwnedMigrationArtifact(target, nonce)) {
                throw IOException("The promoted migration target is not owned by this operation")
            }
            if (validateLibrary(target, cancellationProbe) !is LibraryValidation.Valid) {
                return failure(source, "copy-invalid", "The migrated library failed validation")
            }
            cancellationProbe.checkCanceled()
            redirectCommitted = writeMigrationRedirect(source, target)
            if (!redirectCommitted) {
                return failure(
                    source,
                    "migration-journal-failed",
                    "The migrated library could not be committed safely",
                )
            }
            cleanupCommittedMigration(intent)
            return LibraryDirectoryMigrationResult.Succeeded(activeDirectory = target)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return failure(source, "migration-failed", "The library could not be copied to the target directory")
        } finally {
            if (!redirectCommitted) rollbackMigration(intent)
        }
    }

    private fun recoverInterruptedMigration(
        target: Path,
        cancellationProbe: CancellationProbe,
    ): MigrationIntentRecovery {
        val journal = migrationIntentPath(target) ?: return MigrationIntentRecovery.None
        if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return MigrationIntentRecovery.None
        val intent = readMigrationIntent(target) ?: return MigrationIntentRecovery.Blocked
        val committedTarget = readMigrationRedirect(intent.source)
        if (committedTarget == intent.target) {
            if (validateLibrary(intent.target, cancellationProbe) !is LibraryValidation.Valid) {
                return MigrationIntentRecovery.Blocked
            }
            cleanupCommittedMigration(intent)
            return MigrationIntentRecovery.Committed(intent.source)
        }

        rollbackMigration(intent)
        return if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
            MigrationIntentRecovery.Blocked
        } else {
            MigrationIntentRecovery.RolledBack
        }
    }

    private fun rollbackMigration(intent: MigrationIntent) {
        val stagingClean = deleteOwnedMigrationArtifact(intent.staging, intent.nonce)
        val targetClean = deleteOwnedMigrationArtifact(intent.target, intent.nonce)
        if (stagingClean && targetClean) {
            migrationIntentPath(intent.target)?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun deleteOwnedMigrationArtifact(path: Path, nonce: UUID): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        if (!isOwnedMigrationArtifact(path, nonce)) return false
        return try {
            fileSystem.deleteTree(path)
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                restoreOwnerMarkerAfterFailedCleanup(path, nonce)
                false
            } else {
                true
            }
        } catch (_: Exception) {
            restoreOwnerMarkerAfterFailedCleanup(path, nonce)
            false
        }
    }

    private fun restoreOwnerMarkerAfterFailedCleanup(path: Path, nonce: UUID) {
        if (
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.exists(migrationOwnerMarkerPath(path), LinkOption.NOFOLLOW_LINKS)
        ) {
            runCatching { writeMigrationOwnerMarker(path, nonce) }
        }
    }

    private fun cleanupCommittedMigration(intent: MigrationIntent) {
        val stagingClean = deleteOwnedMigrationArtifact(intent.staging, intent.nonce)
        val ownerClean = removeOwnedMigrationMarker(intent.target, intent.nonce)
        if (stagingClean && ownerClean) {
            migrationIntentPath(intent.target)?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    companion object {
        fun default(): ManagedLibraryDirectoryMigrator =
            ManagedLibraryDirectoryMigrator(NioMigrationFileSystem)

        internal fun withFileSystem(fileSystem: MigrationFileSystem): ManagedLibraryDirectoryMigrator =
            ManagedLibraryDirectoryMigrator(fileSystem)
    }
}

internal fun resolveMigratedLibrary(directory: Path): Path {
    val source = directory.toAbsolutePath().normalize()
    val visited = mutableSetOf(source)
    var current = source
    var followedRedirect = false

    repeat(MAX_MIGRATION_REDIRECT_HOPS) {
        val marker = migrationRedirectPath(current) ?: return source
        if (!Files.isRegularFile(marker)) {
            return if (followedRedirect && validateLibrary(current) is LibraryValidation.Valid) current else source
        }
        val target = runCatching {
            Path.of(Files.readString(marker, StandardCharsets.UTF_8).trim()).toAbsolutePath().normalize()
        }.getOrNull() ?: return source
        if (!visited.add(target)) return source
        current = target
        followedRedirect = true
    }

    val hasAnotherRedirect = migrationRedirectPath(current)?.let { Files.isRegularFile(it) } == true
    return current.takeIf {
        !hasAnotherRedirect && followedRedirect && validateLibrary(it) is LibraryValidation.Valid
    } ?: source
}

internal fun isValidManagedLibraryDirectory(
    directory: Path,
    cancellationProbe: CancellationProbe = CancellationProbe.NONE,
): Boolean = validateLibrary(directory.toAbsolutePath().normalize(), cancellationProbe) is LibraryValidation.Valid

internal data class MigrationIntent(
    val source: Path,
    val target: Path,
    val staging: Path,
    val nonce: UUID,
)

private sealed interface MigrationIntentRecovery {
    data object None : MigrationIntentRecovery
    data object RolledBack : MigrationIntentRecovery
    data object Blocked : MigrationIntentRecovery
    data class Committed(val source: Path) : MigrationIntentRecovery
}

internal fun writeMigrationIntent(intent: MigrationIntent): Boolean {
    val normalized = intent.normalizedOrNull() ?: return false
    val journal = migrationIntentPath(normalized.target) ?: return false
    val content = buildString {
        appendLine("version=$MIGRATION_INTENT_VERSION")
        appendLine("nonce=${normalized.nonce}")
        appendLine("source=${encodeMigrationPath(normalized.source)}")
        appendLine("target=${encodeMigrationPath(normalized.target)}")
        appendLine("staging=${encodeMigrationPath(normalized.staging)}")
    }
    return writeAtomicText(journal, content)
}

private fun readMigrationIntent(target: Path): MigrationIntent? {
    val normalizedTarget = target.toAbsolutePath().normalize()
    val journal = migrationIntentPath(normalizedTarget) ?: return null
    val lines = try {
        if (
            !Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(journal) > MAX_MIGRATION_INTENT_BYTES
        ) {
            return null
        }
        Files.readAllLines(journal, StandardCharsets.UTF_8)
    } catch (_: Exception) {
        return null
    }
    val values = lines.map { line ->
        val separator = line.indexOf('=')
        if (separator <= 0) return null
        line.substring(0, separator) to line.substring(separator + 1)
    }
    if (values.map { it.first }.toSet().size != values.size) return null
    val fields = values.toMap()
    if (fields.keys != MIGRATION_INTENT_FIELDS || fields["version"] != MIGRATION_INTENT_VERSION) return null
    val nonce = fields["nonce"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
    val intent = MigrationIntent(
        source = decodeMigrationPath(fields.getValue("source")) ?: return null,
        target = decodeMigrationPath(fields.getValue("target")) ?: return null,
        staging = decodeMigrationPath(fields.getValue("staging")) ?: return null,
        nonce = nonce,
    ).normalizedOrNull() ?: return null
    return intent.takeIf { it.target == normalizedTarget }
}

private fun MigrationIntent.normalizedOrNull(): MigrationIntent? {
    if (!source.isAbsolute || !target.isAbsolute || !staging.isAbsolute) return null
    val normalized = copy(
        source = source.normalize(),
        target = target.normalize(),
        staging = staging.normalize(),
    )
    if (
        normalized.source == normalized.target ||
        normalized.source.startsWith(normalized.target) ||
        normalized.target.startsWith(normalized.source)
    ) {
        return null
    }
    val expectedStaging = migrationStagingPath(normalized.target, normalized.nonce) ?: return null
    return normalized.takeIf { it.staging == expectedStaging }
}

internal fun migrationIntentPath(target: Path): Path? {
    val normalized = target.toAbsolutePath().normalize()
    val parent = normalized.parent ?: return null
    val name = normalized.fileName?.toString() ?: return null
    return parent.resolve(".$name.focusaide-migration.intent")
}

internal fun isUncommittedMigrationTarget(target: Path): Boolean {
    val normalized = target.toAbsolutePath().normalize()
    val journal = migrationIntentPath(normalized) ?: return false
    if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return false
    val intent = readMigrationIntent(normalized) ?: return true
    return readMigrationRedirect(intent.source) != normalized
}

internal fun migrationStagingPath(target: Path, nonce: UUID): Path? {
    val normalized = target.toAbsolutePath().normalize()
    val parent = normalized.parent ?: return null
    val name = normalized.fileName?.toString() ?: return null
    return parent.resolve(".$name.focusaide-staging-$nonce")
}

internal fun writeMigrationOwnerMarker(directory: Path, nonce: UUID): Boolean {
    val marker = migrationOwnerMarkerPath(directory)
    var created = false
    return try {
        FileChannel.open(
            marker,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        ).use { channel ->
            created = true
            val bytes = StandardCharsets.UTF_8.encode(migrationOwnerContent(nonce))
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        true
    } catch (_: Exception) {
        if (created) runCatching { Files.deleteIfExists(marker) }
        false
    }
}

internal fun migrationOwnerMarkerPath(directory: Path): Path =
    directory.resolve(MIGRATION_OWNER_MARKER_FILE_NAME)

private fun isOwnedMigrationArtifact(directory: Path, nonce: UUID): Boolean {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false
    val marker = migrationOwnerMarkerPath(directory)
    if (
        !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) ||
        runCatching { Files.size(marker) }.getOrDefault(Long.MAX_VALUE) > MAX_MIGRATION_OWNER_BYTES
    ) {
        return false
    }
    return runCatching { Files.readString(marker, StandardCharsets.UTF_8) }
        .getOrNull() == migrationOwnerContent(nonce)
}

private fun removeOwnedMigrationMarker(directory: Path, nonce: UUID): Boolean {
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return true
    val marker = migrationOwnerMarkerPath(directory)
    if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return true
    if (!isOwnedMigrationArtifact(directory, nonce)) return true
    return runCatching { Files.deleteIfExists(marker) }.getOrDefault(false) &&
        !Files.exists(marker, LinkOption.NOFOLLOW_LINKS)
}

internal fun writeMigrationRedirect(source: Path, target: Path): Boolean {
    val marker = migrationRedirectPath(source) ?: return false
    return writeAtomicText(marker, target.toAbsolutePath().normalize().toString())
}

private fun readMigrationRedirect(source: Path): Path? {
    val marker = migrationRedirectPath(source) ?: return null
    if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return null
    return runCatching {
        Path.of(Files.readString(marker, StandardCharsets.UTF_8).trim())
            .takeIf { it.isAbsolute }
            ?.normalize()
    }.getOrNull()
}

private fun writeAtomicText(path: Path, content: String): Boolean {
    val temporary = path.resolveSibling("${path.fileName}.tmp-${UUID.randomUUID()}")
    return try {
        FileChannel.open(
            temporary,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        ).use { channel ->
            val bytes = StandardCharsets.UTF_8.encode(content)
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        try {
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Exception) {
        runCatching { Files.deleteIfExists(temporary) }
        false
    }
}

private fun encodeMigrationPath(path: Path): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(path.toString().toByteArray(StandardCharsets.UTF_8))

private fun decodeMigrationPath(encoded: String): Path? = runCatching {
    val decoded = Base64.getUrlDecoder().decode(encoded).toString(StandardCharsets.UTF_8)
    Path.of(decoded).takeIf(Path::isAbsolute)?.normalize()
}.getOrNull()

private fun migrationOwnerContent(nonce: UUID): String =
    "version=$MIGRATION_INTENT_VERSION\nnonce=$nonce\n"

private fun migrationRedirectPath(source: Path): Path? {
    val normalized = source.toAbsolutePath().normalize()
    val parent = normalized.parent ?: return null
    val name = normalized.fileName?.toString() ?: return null
    return parent.resolve(".$name.focusaide-migrated")
}

internal interface MigrationFileSystem {
    fun copyTree(
        source: Path,
        target: Path,
        cancellationProbe: CancellationProbe = CancellationProbe.NONE,
    )
    fun promote(staging: Path, target: Path)
    fun deleteTree(directory: Path)
}

internal object NioMigrationFileSystem : MigrationFileSystem {
    override fun copyTree(source: Path, target: Path, cancellationProbe: CancellationProbe) {
        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult {
                    cancellationProbe.checkCanceled()
                    if (Files.isSymbolicLink(directory)) {
                        throw IOException("Symbolic links are not supported in a managed library")
                    }
                    Files.createDirectories(target.resolve(source.relativize(directory)))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    cancellationProbe.checkCanceled()
                    if (
                        isLibraryTransientLockFile(file.fileName.toString()) ||
                        file.fileName.toString() == MIGRATION_OWNER_MARKER_FILE_NAME
                    ) {
                        return FileVisitResult.CONTINUE
                    }
                    if (Files.isSymbolicLink(file) || !attributes.isRegularFile) {
                        throw IOException("Unsupported managed-library file")
                    }
                    copyFile(file, target.resolve(source.relativize(file)), cancellationProbe)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    override fun promote(staging: Path, target: Path) {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(staging, target)
        }
    }

    override fun deleteTree(directory: Path) {
        if (!Files.exists(directory)) return
        Files.walkFileTree(
            directory,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                    failure?.let { throw it }
                    Files.delete(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}

private sealed interface LibraryValidation {
    data object Valid : LibraryValidation
    data object Invalid : LibraryValidation
}

private fun validateLibrary(
    directory: Path,
    cancellationProbe: CancellationProbe = CancellationProbe.NONE,
): LibraryValidation {
    cancellationProbe.checkCanceled()
    val database = directory.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME)
    if (!Files.isDirectory(directory) || !Files.isRegularFile(database)) return LibraryValidation.Invalid

    return try {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
                statement.execute("PRAGMA query_only = ON")
                statement.executeQuery("PRAGMA integrity_check").use { result ->
                    if (!result.next() || result.getString(1) != "ok" || result.next()) {
                        return LibraryValidation.Invalid
                    }
                }
                statement.executeQuery("PRAGMA foreign_key_check").use { result ->
                    if (result.next()) return LibraryValidation.Invalid
                }
                statement.executeQuery("PRAGMA user_version").use { result ->
                    if (!result.next() || result.getInt(1) !in 1..SQLITE_LIBRARY_SCHEMA_VERSION) {
                        return LibraryValidation.Invalid
                    }
                }
            }

            val requiredTables = setOf("books", "spine_items", "toc_entries", "progress", "app_state")
            val presentTables = connection.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type = 'table'",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    buildSet {
                        while (result.next()) add(result.getString(1))
                    }
                }
            }
            if (!presentTables.containsAll(requiredTables)) return LibraryValidation.Invalid

            val managedBooks = connection.prepareStatement(
                "SELECT id, managed_file, content_hash FROM books",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) {
                            add(
                                ManagedBookFile(
                                    id = result.getString("id"),
                                    relativePath = result.getString("managed_file"),
                                    expectedHash = result.getString("content_hash"),
                                ),
                            )
                        }
                    }
                }
            }
            val managedBooksDirectory = directory.resolve("books").normalize()
            for (book in managedBooks) {
                cancellationProbe.checkCanceled()
                if (runCatching { UUID.fromString(book.id) }.isFailure) return LibraryValidation.Invalid
                val relativePath = runCatching { Path.of(book.relativePath) }.getOrNull()
                    ?: return LibraryValidation.Invalid
                if (relativePath.isAbsolute) return LibraryValidation.Invalid
                val managedFile = directory.resolve(relativePath).normalize()
                if (managedFile.parent != managedBooksDirectory || !Files.isRegularFile(managedFile)) {
                    return LibraryValidation.Invalid
                }
                if (sha256(managedFile, cancellationProbe) != book.expectedHash) return LibraryValidation.Invalid
                connection.prepareStatement(
                    "SELECT 1 FROM spine_items WHERE book_id = ? LIMIT 1",
                ).use { statement ->
                    statement.setString(1, book.id)
                    statement.executeQuery().use { result ->
                        if (!result.next()) return LibraryValidation.Invalid
                    }
                }
            }
        }
        LibraryValidation.Valid
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        LibraryValidation.Invalid
    }
}

private data class ManagedBookFile(
    val id: String,
    val relativePath: String,
    val expectedHash: String,
)

private fun isEmptyDirectory(directory: Path): Boolean =
    Files.list(directory).use { stream -> !stream.findAny().isPresent }

private fun failure(
    activeDirectory: Path,
    code: String,
    message: String,
): LibraryDirectoryMigrationResult.Failed =
    LibraryDirectoryMigrationResult.Failed(activeDirectory, code, message)

private fun copyFile(source: Path, target: Path, cancellationProbe: CancellationProbe) {
    Files.newInputStream(source).use { input ->
        Files.newOutputStream(target).use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                cancellationProbe.checkCanceled()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
    }
}

private const val MAX_MIGRATION_REDIRECT_HOPS = 8
private const val MIGRATION_INTENT_VERSION = "1"
private const val MIGRATION_OWNER_MARKER_FILE_NAME = ".focusaide-migration-owner"
private const val MAX_MIGRATION_INTENT_BYTES = 32L * 1024
private const val MAX_MIGRATION_OWNER_BYTES = 256L
private val MIGRATION_INTENT_FIELDS = setOf("version", "nonce", "source", "target", "staging")
