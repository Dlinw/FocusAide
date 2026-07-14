package com.dlin.focusaide.library

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.domain.TocEntry
import com.dlin.focusaide.publication.ImportedPublication
import com.dlin.focusaide.publication.PublicationImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ManagedLibraryDirectoryMigratorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun copiesAndValidatesClosedLibraryBeforeSwitchingAndDeletingOldDirectory() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("old-library")
        val targetDirectory = root.resolve("new-library")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "migration body") }
        val progress = ReadingLocator(SpineItemId("chapter"), normalizedCodePointOffset = 4)

        val book = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            val imported = (library.importBook(sourcePublication) as ImportResult.Imported).book
            library.selectBook(imported.id)
            library.saveProgress(imported.id, progress)
            imported
        }
        val transientLocks = listOf(
            LIBRARY_LOCK_FILE_NAME,
            LIBRARY_OPERATION_LOCK_FILE_NAME,
            LIBRARY_SCHEMA_LOCK_FILE_NAME,
        )
        transientLocks.forEach { lockFile -> assertTrue(Files.isRegularFile(sourceDirectory.resolve(lockFile))) }

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Succeeded

        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertNull(result.leftoverDirectory)
        assertFalse(Files.exists(sourceDirectory))
        assertTrue(Files.isRegularFile(targetDirectory.resolve("library.db")))
        transientLocks.forEach { lockFile -> assertFalse(Files.exists(targetDirectory.resolve(lockFile))) }

        SqliteManagedLibrary.open(targetDirectory, MigrationFixtureImporter()).use { migrated ->
            assertEquals(listOf(book.id), migrated.books().map { it.id })
            assertEquals(book.id, migrated.currentBookId())
            assertEquals(progress, migrated.progress(book.id))
            assertTrue(Files.isRegularFile(migrated.books().single().managedFile))
        }
        assertEquals("migration body", Files.readString(sourcePublication))
    }

    @Test
    fun reportsExistingValidLibraryAsConflictWithoutMergingOrChangingEitherLibrary() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("existing-library")
        val sourcePublication = root.resolve("active.epub").also { Files.writeString(it, "active body") }
        val targetPublication = root.resolve("existing.epub").also { Files.writeString(it, "existing body") }

        val sourceBook = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(sourcePublication) as ImportResult.Imported).book
        }
        val targetBook = SqliteManagedLibrary.open(targetDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(targetPublication) as ImportResult.Imported).book
        }

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.ExistingLibraryConflict

        assertEquals(sourceDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.existingDirectory)
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { active ->
            assertEquals(listOf(sourceBook.id), active.books().map { it.id })
        }
        SqliteManagedLibrary.open(targetDirectory, MigrationFixtureImporter()).use { existing ->
            assertEquals(listOf(targetBook.id), existing.books().map { it.id })
        }
    }

    @Test
    fun keepsMigratedLibraryActiveAndReportsLeftoverWhenOldDirectoryCannotBeDeleted() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("old-library").toAbsolutePath().normalize()
        val targetDirectory = root.resolve("new-library")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "leftover body") }

        val book = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(sourcePublication) as ImportResult.Imported).book
        }
        val failingDeletion = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun deleteTree(directory: Path) {
                if (directory.toAbsolutePath().normalize() == sourceDirectory) {
                    throw IOException("simulated old-directory cleanup failure")
                }
                NioMigrationFileSystem.deleteTree(directory)
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(failingDeletion)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Succeeded

        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertEquals(sourceDirectory, result.leftoverDirectory)
        assertTrue(Files.isDirectory(sourceDirectory))
        SqliteManagedLibrary.open(targetDirectory, MigrationFixtureImporter()).use { migrated ->
            assertEquals(listOf(book.id), migrated.books().map { it.id })
        }
    }

    @Test
    fun releasesTheSourceLeaseBeforeCleaningUpTheOldDirectory() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("old-library").toAbsolutePath().normalize()
        val targetDirectory = root.resolve("new-library")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "portable cleanup") }
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val cleanupObservedWithoutSourceLease = AtomicBoolean(false)
        val leaseCheckingFileSystem = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun deleteTree(directory: Path) {
                if (directory.toAbsolutePath().normalize() == sourceDirectory) {
                    val cleanupLease = LibraryProcessLocks.tryAcquireExclusive(sourceDirectory)
                        ?: throw IOException("source lease was still held during cleanup")
                    cleanupLease.use { cleanupObservedWithoutSourceLease.set(true) }
                }
                NioMigrationFileSystem.deleteTree(directory)
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(leaseCheckingFileSystem)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Succeeded

        assertTrue(cleanupObservedWithoutSourceLease.get())
        assertNull(result.leftoverDirectory)
        assertFalse(Files.exists(sourceDirectory))
        assertTrue(Files.isRegularFile(targetDirectory.resolve("library.db")))
    }

    @Test
    fun copyFailureLeavesOldLibraryActiveAndRemovesPartialStagingDirectory() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("failed-target")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "preserved body") }

        val book = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(sourcePublication) as ImportResult.Imported).book
        }
        val failingCopy = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun copyTree(source: Path, target: Path, cancellationProbe: CancellationProbe) {
                cancellationProbe.checkCanceled()
                Files.createDirectories(target)
                Files.writeString(target.resolve("partial"), "incomplete")
                throw IOException("simulated cross-filesystem copy failure")
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(failingCopy)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Failed

        assertEquals(sourceDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertEquals("migration-failed", result.code)
        assertFalse(Files.exists(targetDirectory))
        assertFalse(
            Files.list(root).use { stream ->
                stream.anyMatch { it.fileName.toString().contains("focusaide-staging") }
            },
        )
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { active ->
            assertEquals(listOf(book.id), active.books().map { it.id })
        }
    }

    @Test
    fun recoversOwnedPrePromotionStagingWithoutTouchingUnrelatedLookalikes() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("pre-promote-source")
        val targetDirectory = root.resolve("pre-promote-target")
        val sourcePublication = root.resolve("pre-promote.epub").also { Files.writeString(it, "pre promote body") }
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val interrupted = stageInterruptedMigration(sourceDirectory, targetDirectory, promoted = false, committed = false)
        val unrelated = root.resolve(".${targetDirectory.fileName}.focusaide-staging-unrelated")
        Files.createDirectory(unrelated)
        Files.writeString(unrelated.resolve("foreign.txt"), "must survive")

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Succeeded

        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertFalse(Files.exists(interrupted.staging))
        assertEquals("must survive", Files.readString(unrelated.resolve("foreign.txt")))
        assertFalse(Files.exists(checkNotNull(migrationIntentPath(targetDirectory))))
        assertFalse(Files.exists(migrationOwnerMarkerPath(targetDirectory)))
    }

    @Test
    fun rollsBackOwnedPromotedTargetWhenRedirectWasNeverCommitted() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("promoted-source")
        val targetDirectory = root.resolve("promoted-target")
        val sourcePublication = root.resolve("promoted.epub").also { Files.writeString(it, "promoted body") }
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        stageInterruptedMigration(sourceDirectory, targetDirectory, promoted = true, committed = false)
        Files.writeString(targetDirectory.resolve("old-promoted-copy.txt"), "must be rolled back")
        assertTrue(isUncommittedMigrationTarget(targetDirectory))

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Succeeded

        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertFalse(Files.exists(targetDirectory.resolve("old-promoted-copy.txt")))
        assertFalse(Files.exists(checkNotNull(migrationIntentPath(targetDirectory))))
        assertFalse(Files.exists(migrationOwnerMarkerPath(targetDirectory)))
    }

    @Test
    fun keepsCommittedPromotedTargetAndFinishesJournalCleanup() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("committed-source")
        val targetDirectory = root.resolve("committed-target")
        val sourcePublication = root.resolve("committed.epub").also { Files.writeString(it, "committed body") }
        val imported = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(sourcePublication) as ImportResult.Imported).book
        }
        stageInterruptedMigration(sourceDirectory, targetDirectory, promoted = true, committed = true)
        Files.writeString(targetDirectory.resolve("committed-sentinel.txt"), "must survive")
        assertFalse(isUncommittedMigrationTarget(targetDirectory))

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Succeeded

        assertEquals(targetDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertEquals("must survive", Files.readString(targetDirectory.resolve("committed-sentinel.txt")))
        assertFalse(Files.exists(sourceDirectory))
        assertFalse(Files.exists(checkNotNull(migrationIntentPath(targetDirectory))))
        assertFalse(Files.exists(migrationOwnerMarkerPath(targetDirectory)))
        SqliteManagedLibrary.open(targetDirectory, MigrationFixtureImporter()).use { library ->
            assertEquals(listOf(imported.id), library.books().map { it.id })
        }
    }

    @Test
    fun neverDeletesTargetWhoseOwnerMarkerDoesNotMatchTheJournalNonce() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("foreign-owner-source")
        val targetDirectory = root.resolve("foreign-owner-target")
        val sourcePublication = root.resolve("foreign-owner.epub").also { Files.writeString(it, "source body") }
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val nonce = UUID.randomUUID()
        val intent = MigrationIntent(
            source = sourceDirectory.toAbsolutePath().normalize(),
            target = targetDirectory.toAbsolutePath().normalize(),
            staging = checkNotNull(migrationStagingPath(targetDirectory, nonce)),
            nonce = nonce,
        )
        assertTrue(writeMigrationIntent(intent))
        Files.createDirectory(targetDirectory)
        assertTrue(writeMigrationOwnerMarker(targetDirectory, UUID.randomUUID()))
        Files.writeString(targetDirectory.resolve("foreign.txt"), "must survive")

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Failed

        assertEquals("migration-recovery-blocked", result.code)
        assertEquals("must survive", Files.readString(targetDirectory.resolve("foreign.txt")))
        assertTrue(Files.exists(migrationOwnerMarkerPath(targetDirectory)))
        assertTrue(Files.exists(checkNotNull(migrationIntentPath(targetDirectory))))
        assertTrue(Files.isRegularFile(sourceDirectory.resolve("library.db")))

        val retried = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Failed
        assertEquals("migration-recovery-blocked", retried.code)
        assertEquals("must survive", Files.readString(targetDirectory.resolve("foreign.txt")))
        assertTrue(Files.exists(checkNotNull(migrationIntentPath(targetDirectory))))
    }

    @Test
    fun rejectsStagedLibraryWhenManagedFileDoesNotMatchRecordedFingerprint() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("invalid-target")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "fingerprinted body") }

        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val corruptingCopy = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun copyTree(source: Path, target: Path, cancellationProbe: CancellationProbe) {
                NioMigrationFileSystem.copyTree(source, target, cancellationProbe)
                val managedFile = Files.list(target.resolve("books")).use { it.findFirst().orElseThrow() }
                Files.writeString(managedFile, "tampered after copy")
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(corruptingCopy)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Failed

        assertEquals("copy-invalid", result.code)
        assertEquals(sourceDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertTrue(Files.isDirectory(sourceDirectory))
        assertFalse(Files.exists(targetDirectory))
    }

    @Test
    fun rejectsSourceLibraryWhoseManagedFileIsOutsideTheBooksDirectory() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("target-library")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "managed body") }
        val imported = SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            (library.importBook(sourcePublication) as ImportResult.Imported).book
        }
        val cacheCopy = sourceDirectory.resolve("cache/untrusted-copy.epub")
        Files.copy(imported.managedFile, cacheCopy)
        DriverManager.getConnection("jdbc:sqlite:${sourceDirectory.resolve("library.db").toAbsolutePath()}").use { database ->
            database.prepareStatement("UPDATE books SET managed_file = ? WHERE id = ?").use { statement ->
                statement.setString(1, "cache/untrusted-copy.epub")
                statement.setString(2, imported.id.value)
                statement.executeUpdate()
            }
        }

        val result = ManagedLibraryDirectoryMigrator.default().migrate(sourceDirectory, targetDirectory)
            as LibraryDirectoryMigrationResult.Failed

        assertEquals("source-invalid", result.code)
        assertFalse(Files.exists(targetDirectory))
        assertTrue(Files.isRegularFile(imported.managedFile))
        assertTrue(Files.isRegularFile(cacheCopy))
    }

    @Test
    fun rejectsStagedLibraryWhenCopiedSqliteDatabaseFailsIntegrityValidation() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("invalid-target")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "database body") }

        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val corruptingCopy = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun copyTree(source: Path, target: Path, cancellationProbe: CancellationProbe) {
                NioMigrationFileSystem.copyTree(source, target, cancellationProbe)
                Files.writeString(target.resolve("library.db"), "not a sqlite database")
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(corruptingCopy)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Failed

        assertEquals("copy-invalid", result.code)
        assertEquals(sourceDirectory.toAbsolutePath().normalize(), result.activeDirectory)
        assertTrue(Files.isDirectory(sourceDirectory))
        assertFalse(Files.exists(targetDirectory))
    }

    @Test
    fun neverDeletesFilesThatAppearInTheTargetWhileTheCopyIsBeingValidated() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("active-library")
        val targetDirectory = root.resolve("contended-target")
        val sourcePublication = root.resolve("source.epub").also { Files.writeString(it, "source body") }
        SqliteManagedLibrary.open(sourceDirectory, MigrationFixtureImporter()).use { library ->
            library.importBook(sourcePublication)
        }
        val foreignFile = targetDirectory.resolve("created-by-another-process.txt")
        val contendedPromotion = object : MigrationFileSystem by NioMigrationFileSystem {
            override fun promote(staging: Path, target: Path) {
                Files.createDirectories(target)
                Files.writeString(foreignFile, "must survive")
                NioMigrationFileSystem.promote(staging, target)
            }
        }

        val result = ManagedLibraryDirectoryMigrator.withFileSystem(contendedPromotion)
            .migrate(sourceDirectory, targetDirectory) as LibraryDirectoryMigrationResult.Failed

        assertEquals("migration-failed", result.code)
        assertEquals("must survive", Files.readString(foreignFile))
        assertTrue(Files.isRegularFile(sourceDirectory.resolve("library.db")))
    }
}

private fun stageInterruptedMigration(
    sourceDirectory: Path,
    targetDirectory: Path,
    promoted: Boolean,
    committed: Boolean,
): MigrationIntent {
    val source = sourceDirectory.toAbsolutePath().normalize()
    val target = targetDirectory.toAbsolutePath().normalize()
    val nonce = UUID.randomUUID()
    val staging = checkNotNull(migrationStagingPath(target, nonce))
    val intent = MigrationIntent(source, target, staging, nonce)
    check(writeMigrationIntent(intent))
    Files.createDirectory(staging)
    check(writeMigrationOwnerMarker(staging, nonce))
    NioMigrationFileSystem.copyTree(source, staging)
    if (promoted) NioMigrationFileSystem.promote(staging, target)
    if (committed) check(writeMigrationRedirect(source, target))
    return intent
}

private class MigrationFixtureImporter : PublicationImporter {
    override fun supports(source: Path): Boolean = true

    override fun importPublication(source: Path): ImportedPublication {
        val body = Files.readString(source)
        return ImportedPublication(
            title = "Migrated publication",
            author = "Fixture author",
            format = BookFormat.EPUB,
            spine = listOf(
                SpineItem(
                    id = SpineItemId("chapter"),
                    title = "Chapter",
                    plainText = body,
                    sanitizedHtml = SanitizedHtml("<p>$body</p>"),
                ),
            ),
            tableOfContents = listOf(TocEntry("Chapter", SpineItemId("chapter"))),
        )
    }
}
