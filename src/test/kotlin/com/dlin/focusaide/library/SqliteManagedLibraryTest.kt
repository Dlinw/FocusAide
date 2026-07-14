package com.dlin.focusaide.library

import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.BookId
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.domain.TocEntry
import com.dlin.focusaide.publication.ImportedPublication
import com.dlin.focusaide.publication.PublicationImportException
import com.dlin.focusaide.publication.PublicationImporter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SqliteManagedLibraryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun importsManagedCopyAndRestoresCatalogDocumentSessionAndProgress() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("managed-library")
        val source = root.resolve("guide.epub")
        val sourceBytes = "first publication".toByteArray(StandardCharsets.UTF_8)
        Files.write(source, sourceBytes)

        var restoredBookId: BookId? = null
        val locator = ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 3)

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            assertFalse("Opening an unused library must not create the default directory", Files.exists(dataDirectory))

            val imported = library.importBook(source) as ImportResult.Imported
            val bookId = imported.book.id
            restoredBookId = bookId

            assertFalse(imported.duplicate)
            assertArrayEquals(sourceBytes, Files.readAllBytes(source))
            assertTrue(Files.exists(imported.book.managedFile))
            assertArrayEquals(sourceBytes, Files.readAllBytes(imported.book.managedFile))
            assertTrue(imported.book.managedFile.startsWith(dataDirectory.resolve("books")))
            assertEquals(listOf("fixture warning"), imported.book.warnings)
            assertEquals(listOf("First", "Second"), library.document(bookId)?.spine?.map { it.title })
            assertEquals(listOf("First", "Second"), library.document(bookId)?.tableOfContents?.map { it.title })
            assertEquals(3L, library.document(bookId)?.tableOfContents?.last()?.normalizedCodePointOffset)
            assertEquals(3L, library.document(bookId)?.spine?.last()?.anchors?.get("details"))

            library.selectBook(bookId)
            library.saveProgress(bookId, locator)
        }

        val bookId = requireNotNull(restoredBookId)
        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { restored ->
            assertEquals(listOf(bookId), restored.books().map { it.id })
            assertEquals(bookId, restored.currentBookId())
            assertEquals(locator, restored.progress(bookId))
            assertEquals("first publication", restored.document(bookId)?.spine?.first()?.plainText)
        }
    }

    @Test
    fun deduplicatesIdenticalBytesAndKeepsSameTitleWithDifferentBytes() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("library")
        val first = root.resolve("first.epub").also { Files.writeString(it, "same bytes") }
        val duplicate = root.resolve("renamed.epub").also { Files.writeString(it, "same bytes") }
        val edition = root.resolve("edition.epub").also { Files.writeString(it, "different bytes") }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            val original = library.importBook(first) as ImportResult.Imported
            val duplicateResult = library.importBook(duplicate) as ImportResult.Imported
            val editionResult = library.importBook(edition) as ImportResult.Imported

            assertFalse(original.duplicate)
            assertTrue(duplicateResult.duplicate)
            assertEquals(original.book.id, duplicateResult.book.id)
            assertFalse(editionResult.duplicate)
            assertEquals("Shared title", original.book.title)
            assertEquals("Shared title", editionResult.book.title)
            assertEquals(2, library.books().size)
        }

        assertEquals(3, queryInt(dataDirectory.resolve("library.db"), "SELECT COUNT(*) FROM import_records"))
        assertEquals(
            1,
            queryInt(
                dataDirectory.resolve("library.db"),
                "SELECT COUNT(*) FROM import_records WHERE outcome = 'DUPLICATE'",
            ),
        )
    }

    @Test
    fun failedFileDoesNotRollBackSuccessfulImportsOrLeaveManagedContent() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("library")
        val first = root.resolve("first.epub").also { Files.writeString(it, "first") }
        val broken = root.resolve("broken.epub").also { Files.writeString(it, "FAIL malformed") }
        val second = root.resolve("second.epub").also { Files.writeString(it, "second") }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            assertTrue(library.importBook(first) is ImportResult.Imported)
            val failure = library.importBook(broken) as ImportResult.Failed
            assertEquals("malformed-publication", failure.code)
            assertTrue(library.importBook(second) is ImportResult.Imported)

            assertEquals(2, library.books().size)
            assertEquals(2, Files.list(dataDirectory.resolve("books")).use { it.count() })
            assertEquals(0, Files.list(dataDirectory.resolve("staging")).use { it.count() })
        }

        assertEquals(
            1,
            queryInt(
                dataDirectory.resolve("library.db"),
                "SELECT COUNT(*) FROM import_records WHERE outcome = 'FAILED' AND error_code = 'malformed-publication'",
            ),
        )
    }

    @Test
    fun deletingBookRemovesManagedDataButNeverTouchesSource() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("library")
        val source = root.resolve("source.epub").also { Files.writeString(it, "source stays") }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            val imported = (library.importBook(source) as ImportResult.Imported).book
            library.selectBook(imported.id)
            library.saveProgress(imported.id, ReadingLocator(SpineItemId("chapter-1"), 2))

            assertTrue(library.deleteBook(imported.id))
            assertFalse(Files.exists(imported.managedFile))
            assertTrue(Files.exists(source))
            assertEquals("source stays", Files.readString(source))
            assertTrue(library.books().isEmpty())
            assertNull(library.document(imported.id))
            assertNull(library.currentBookId())
            assertNull(library.progress(imported.id))
            assertFalse(library.deleteBook(imported.id))
        }
    }

    @Test
    fun deletingBookPreservesSchemaMigrationBackups() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("library-with-backup")
        val source = root.resolve("backed-up.epub").also { Files.writeString(it, "managed publication") }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            val imported = (library.importBook(source) as ImportResult.Imported).book
            val backup = dataDirectory.resolve("backups/library-v1-preserved.db")
                .also { Files.writeString(it, "preserve this migration backup") }

            assertTrue(library.deleteBook(imported.id))

            assertTrue(Files.isRegularFile(backup))
            assertEquals("preserve this migration backup", Files.readString(backup))
        }
    }

    @Test
    fun firstReopeningImmediatelyReconcilesInterruptedManagedFileOperations() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("recovery-library")
        val source = root.resolve("recovery.epub").also { Files.writeString(it, "recoverable") }
        val imported = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            (library.importBook(source) as ImportResult.Imported).book
        }
        val stagedDeletion = dataDirectory.resolve("staging")
            .resolve("delete-${imported.id.value}-${UUID.randomUUID()}")
        Files.move(imported.managedFile, stagedDeletion)
        val orphan = dataDirectory.resolve("books/orphan.epub")
        Files.writeString(orphan, "orphan")

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { recovered ->
            assertEquals(listOf(imported.id), recovered.books().map { it.id })
            assertNotNull(recovered.document(imported.id))
            assertTrue(Files.isRegularFile(imported.managedFile))
            assertFalse(Files.exists(stagedDeletion))
            assertFalse(Files.exists(orphan))
        }
    }

    @Test
    fun sameInstanceRetriesDeferredReconciliationOnItsNextPublicAccess() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("deferred-recovery-library")
        val source = root.resolve("deferred-recovery.epub").also { Files.writeString(it, "recover later") }
        val imported = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            (library.importBook(source) as ImportResult.Imported).book
        }
        val stagedDeletion = dataDirectory.resolve("staging")
            .resolve("delete-${imported.id.value}-${UUID.randomUUID()}")
        Files.move(imported.managedFile, stagedDeletion)
        val orphan = dataDirectory.resolve("books/deferred-orphan.epub")
        Files.writeString(orphan, "orphan")
        val activeOperation = LibraryProcessLocks.acquireOperationShared(dataDirectory)
        val observer = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter())

        try {
            assertEquals(listOf(imported.id), observer.books().map { it.id })
            assertTrue(Files.isRegularFile(stagedDeletion))
            assertTrue(Files.isRegularFile(orphan))

            activeOperation.close()
            assertEquals(listOf(imported.id), observer.books().map { it.id })

            assertTrue(Files.isRegularFile(imported.managedFile))
            assertFalse(Files.exists(stagedDeletion))
            assertFalse(Files.exists(orphan))
        } finally {
            activeOperation.close()
            observer.close()
        }
    }

    @Test
    fun alreadyOpenObserverReconcilesAnotherProcessCrashWhenBooksAreRefreshed() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("already-open-recovery-library")
        val source = root.resolve("already-open-recovery.epub").also { Files.writeString(it, "recover on refresh") }
        val imported = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            (library.importBook(source) as ImportResult.Imported).book
        }
        val observer = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter())

        try {
            assertEquals(listOf(imported.id), observer.books().map { it.id })
            val stagedDeletion = dataDirectory.resolve("staging")
                .resolve("delete-${imported.id.value}-${UUID.randomUUID()}")
            Files.move(imported.managedFile, stagedDeletion)
            val orphan = dataDirectory.resolve("books/already-open-orphan.epub")
            Files.writeString(orphan, "orphan")

            assertEquals(listOf(imported.id), observer.books().map { it.id })

            assertTrue(Files.isRegularFile(imported.managedFile))
            assertFalse(Files.exists(stagedDeletion))
            assertFalse(Files.exists(orphan))
        } finally {
            observer.close()
        }
    }

    @Test
    fun initializationWaitsUntilAnExclusiveMigrationTargetLeaseIsReleased() {
        val dataDirectory = temporaryFolder.root.toPath().resolve("migration-target-initialization")
        val migration = checkNotNull(LibraryProcessLocks.tryAcquireMigrationTarget(dataDirectory))
        val started = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()

        try {
            val initializing = executor.submit<List<BookId>> {
                started.countDown()
                try {
                    SqliteManagedLibrary.create(dataDirectory).use { library -> library.books().map { it.id } }
                } finally {
                    completed.countDown()
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertFalse(completed.await(250, TimeUnit.MILLISECONDS))
            assertFalse(Files.exists(dataDirectory))

            migration.close()

            assertTrue(completed.await(5, TimeUnit.SECONDS))
            assertTrue(initializing.get(5, TimeUnit.SECONDS).isEmpty())
            assertTrue(Files.isRegularFile(dataDirectory.resolve("library.db")))
        } finally {
            migration.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun initializationRejectsAnUncommittedPromotedMigrationTarget() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("journal-source").toAbsolutePath().normalize()
        val targetDirectory = root.resolve("journal-target").toAbsolutePath().normalize()
        val nonce = UUID.randomUUID()
        val staging = checkNotNull(migrationStagingPath(targetDirectory, nonce))
        assertTrue(
            writeMigrationIntent(
                MigrationIntent(
                    source = sourceDirectory,
                    target = targetDirectory,
                    staging = staging,
                    nonce = nonce,
                ),
            ),
        )
        val publication = root.resolve("blocked-by-journal.epub").also { Files.writeString(it, "blocked") }

        SqliteManagedLibrary.open(targetDirectory, FixturePublicationImporter()).use { library ->
            val result = library.importBook(publication)

            assertTrue(result is ImportResult.Failed)
            assertEquals("library-unavailable", (result as ImportResult.Failed).code)
            assertFalse(Files.exists(targetDirectory))
        }
    }

    @Test
    fun reopeningWhileAnotherProcessImportsDoesNotReconcileItsActiveStagingFile() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("concurrent-import-library")
        val source = root.resolve("concurrent.epub").also { Files.writeString(it, "concurrent body") }
        val importStarted = CountDownLatch(1)
        val continueImport = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val owner = SqliteManagedLibrary.open(
            dataDirectory,
            BlockingPublicationImporter(importStarted, continueImport),
        )

        try {
            owner.books()
            val importing = executor.submit<ImportResult> { owner.importBook(source) }
            assertTrue(importStarted.await(5, TimeUnit.SECONDS))

            SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { observer ->
                observer.books()
            }

            continueImport.countDown()
            val result = importing.get(5, TimeUnit.SECONDS)
            assertTrue(result is ImportResult.Imported)
            assertTrue(Files.isRegularFile((result as ImportResult.Imported).book.managedFile))
        } finally {
            continueImport.countDown()
            executor.shutdownNow()
            owner.close()
        }
    }

    @Test
    fun reopeningWhileAnotherProcessDeletesDoesNotRestoreItsStagedManagedFile() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("concurrent-delete-library")
        val source = root.resolve("delete-concurrently.epub").also { Files.writeString(it, "delete body") }
        val owner = SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter())
        val executor = Executors.newSingleThreadExecutor()
        var blocker: java.sql.Connection? = null

        try {
            val imported = (owner.importBook(source) as ImportResult.Imported).book
            val writeBlocker = DriverManager.getConnection(
                "jdbc:sqlite:${dataDirectory.resolve("library.db").toAbsolutePath()}",
            )
            blocker = writeBlocker
            writeBlocker.createStatement().use { statement -> statement.execute("BEGIN IMMEDIATE") }
            val deleting = executor.submit<Boolean> { owner.deleteBook(imported.id) }
            assertTrue(
                awaitDirectoryEntry(dataDirectory.resolve("staging")) {
                    it.fileName.toString().startsWith("delete-${imported.id.value}-")
                },
            )

            SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { observer ->
                assertEquals(listOf(imported.id), observer.books().map { it.id })
            }

            writeBlocker.createStatement().use { statement -> statement.execute("COMMIT") }
            assertTrue(deleting.get(5, TimeUnit.SECONDS))
            assertFalse(Files.exists(imported.managedFile))
            assertEquals(0, Files.list(dataDirectory.resolve("staging")).use { it.count() })
        } finally {
            blocker?.let { connection ->
                runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }
                connection.close()
            }
            executor.shutdownNow()
            owner.close()
        }
    }

    @Test
    fun importsNeverWriteBodyTextOrFullSourcePathsToProcessLogs() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("private-log-library")
        val successBody = "PRIVATE-SUCCESS-BODY-51f3"
        val failureBody = "FAIL PRIVATE-FAILURE-BODY-9a27"
        val success = root.resolve("private-success.epub").also { Files.writeString(it, successBody) }
        val failure = root.resolve("private-failure.epub").also { Files.writeString(it, failureBody) }
        val output = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err

        try {
            PrintStream(output, true, StandardCharsets.UTF_8).use { capture ->
                System.setOut(capture)
                System.setErr(capture)
                SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
                    library.importBook(success)
                    library.importBook(failure)
                }
            }
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        val logs = output.toString(StandardCharsets.UTF_8)
        assertFalse(logs.contains(successBody))
        assertFalse(logs.contains(failureBody))
        assertFalse(logs.contains(success.toAbsolutePath().toString()))
        assertFalse(logs.contains(failure.toAbsolutePath().toString()))
    }

    @Test
    fun configuresWalAndMigratesVersionOneDatabaseAfterCreatingBackup() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("library")
        val source = root.resolve("source.epub").also { Files.writeString(it, "migration fixture") }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { library ->
            library.importBook(source)
        }

        val database = dataDirectory.resolve("library.db")
        DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE import_records")
                statement.execute("PRAGMA user_version = 1")
            }
        }

        SqliteManagedLibrary.open(dataDirectory, FixturePublicationImporter()).use { migrated ->
            assertEquals(1, migrated.books().size)
        }

        assertEquals(3, queryInt(database, "PRAGMA user_version"))
        assertEquals("wal", queryString(database, "PRAGMA journal_mode"))
        assertEquals(1, queryInt(database, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'import_records'"))

        val backups = Files.list(dataDirectory.resolve("backups")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".db") }.toList()
        }
        assertEquals(1, backups.size)
        assertEquals("ok", queryString(backups.single(), "PRAGMA integrity_check"))
    }
}

private class FixturePublicationImporter : PublicationImporter {
    override fun supports(source: Path): Boolean = source.fileName.toString().endsWith(".epub", ignoreCase = true)

    override fun importPublication(source: Path): ImportedPublication {
        val content = Files.readString(source)
        if (content.startsWith("FAIL")) {
            throw PublicationImportException("malformed-publication", "The fixture publication is malformed")
        }
        return ImportedPublication(
            title = "Shared title",
            author = "Fixture author",
            format = BookFormat.EPUB,
            spine = listOf(
                SpineItem(
                    id = SpineItemId("chapter-1"),
                    title = "First",
                    plainText = content,
                    sanitizedHtml = SanitizedHtml("<p>$content</p>"),
                ),
                SpineItem(
                    id = SpineItemId("chapter-2"),
                    title = "Second",
                    plainText = "second chapter",
                    sanitizedHtml = SanitizedHtml("<p>second chapter</p>"),
                    anchors = mapOf("details" to 3L),
                ),
            ),
            tableOfContents = listOf(
                TocEntry("First", SpineItemId("chapter-1")),
                TocEntry(
                    "Second",
                    SpineItemId("chapter-2"),
                    normalizedCodePointOffset = 3L,
                ),
            ),
            warnings = listOf("fixture warning"),
        )
    }
}

private class BlockingPublicationImporter(
    private val started: CountDownLatch,
    private val proceed: CountDownLatch,
) : PublicationImporter {
    override fun supports(source: Path): Boolean = true

    override fun importPublication(source: Path): ImportedPublication {
        started.countDown()
        check(proceed.await(5, TimeUnit.SECONDS)) { "Timed out waiting to finish the fixture import" }
        return FixturePublicationImporter().importPublication(source)
    }
}

private fun queryInt(database: Path, sql: String): Int =
    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getInt(1)
            }
        }
    }

private fun queryString(database: Path, sql: String): String =
    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getString(1)
            }
        }
    }

private fun awaitDirectoryEntry(directory: Path, predicate: (Path) -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
        if (Files.isDirectory(directory) && Files.list(directory).use { entries -> entries.anyMatch(predicate) }) {
            return true
        }
        Thread.sleep(10)
    }
    return false
}
