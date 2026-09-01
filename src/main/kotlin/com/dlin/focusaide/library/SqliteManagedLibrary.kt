package com.dlin.focusaide.library

import com.dlin.focusaide.domain.Book
import com.dlin.focusaide.domain.BookDocument
import com.dlin.focusaide.domain.BookFormat
import com.dlin.focusaide.domain.BookId
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.SanitizedHtml
import com.dlin.focusaide.domain.SpineItem
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.domain.TocEntry
import com.dlin.focusaide.publication.ImportedPublication
import com.dlin.focusaide.publication.EpubArchive
import com.dlin.focusaide.publication.PublicationHtmlSanitizer
import com.dlin.focusaide.publication.PublicationContentExtractor
import com.dlin.focusaide.publication.PublicationImportException
import com.dlin.focusaide.publication.PublicationImportLimits
import com.dlin.focusaide.publication.PublicationImporter
import com.dlin.focusaide.publication.PublicationImporters
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID

/**
 * Owns both sides of the managed-library invariant: SQLite metadata and the files it describes.
 * Callers never need to choreograph repository writes with managed-file operations.
 */
class SqliteManagedLibrary private constructor(
    private val dataDirectory: Path,
    private val publicationImporter: PublicationImporter,
    private val renderLimits: PublicationImportLimits,
) : ManagedLibrary {
    private val databasePath = dataDirectory.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME)
    private val booksDirectory = dataDirectory.resolve("books")
    private val stagingDirectory = dataDirectory.resolve("staging")
    private val cacheDirectory = dataDirectory.resolve("cache")
    private val backupsDirectory = dataDirectory.resolve("backups")

    private var connection: Connection? = null
    private var processLock: LibraryLockLease? = null
    private var reconciliationPending = false
    private var closed = false
    private val richHtmlCache = object : LinkedHashMap<ChapterCacheKey, SanitizedHtml>(16, 0.75f, true) {}
    private var richHtmlCacheCharacters = 0L
    private val documentCache = object : LinkedHashMap<BookId, BookDocument>(4, 0.75f, true) {}

    @Synchronized
    override fun importBook(
        source: Path,
        cancellationProbe: CancellationProbe,
        textEncodingOverride: String?,
    ): ImportResult {
        checkOpen()
        cancellationProbe.checkCanceled()
        val sourceFileName = source.fileName?.toString() ?: "publication"
        val database = try {
            ensureStorage()
        } catch (failure: Exception) {
            return ImportResult.Failed(
                sourceFileName = sourceFileName,
                code = "library-unavailable",
                message = "The managed library is unavailable",
            )
        }
        cancellationProbe.checkCanceled()

        val operationLease = try {
            LibraryProcessLocks.acquireOperationShared(dataDirectory)
        } catch (failure: Exception) {
            return ImportResult.Failed(
                sourceFileName = sourceFileName,
                code = "library-unavailable",
                message = "The managed library is unavailable",
            )
        }
        return operationLease.use {
            importBookUnderOperationLock(
                database = database,
                source = source,
                sourceFileName = sourceFileName,
                cancellationProbe = cancellationProbe,
                textEncodingOverride = textEncodingOverride,
            )
        }
    }

    private fun importBookUnderOperationLock(
        database: Connection,
        source: Path,
        sourceFileName: String,
        cancellationProbe: CancellationProbe,
        textEncodingOverride: String?,
    ): ImportResult {
        var stagingFile: Path? = null
        var contentHash: String? = null
        try {
            if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
                return failedImport(
                    database,
                    source,
                    sourceFileName,
                    contentHash = null,
                    code = "source-unavailable",
                    message = "The selected file is unavailable",
                )
            }
            if (Files.size(source) > MAX_MANAGED_SOURCE_BYTES) {
                return failedImport(
                    database,
                    source,
                    sourceFileName,
                    contentHash = null,
                    code = "source-too-large",
                    message = "The publication exceeds the 200 MiB safety limit",
                )
            }

            stagingFile = createStagingCopy(source, sourceFileName, cancellationProbe)
            contentHash = sha256(stagingFile, cancellationProbe)

            findBookByHash(database, contentHash)?.let { duplicate ->
                recordImport(
                    database = database,
                    source = source,
                    sourceFileName = sourceFileName,
                    contentHash = contentHash,
                    bookId = duplicate.id,
                    outcome = ImportOutcome.DUPLICATE,
                )
                return ImportResult.Imported(duplicate, duplicate = true)
            }

            val publication = publicationImporter.importPublication(
                source = stagingFile,
                cancellationProbe = cancellationProbe,
                textEncodingOverride = textEncodingOverride,
            )
            require(publication.spine.isNotEmpty()) { "An imported publication must contain a readable spine" }
            cancellationProbe.checkCanceled()

            val bookId = BookId(UUID.randomUUID().toString())
            val managedFile = booksDirectory.resolve("${bookId.value}.${publication.format.fileExtension}")
            moveAtomically(stagingFile, managedFile)
            stagingFile = null

            val relativeManagedFile = dataDirectory.relativize(managedFile).toString()
            val book = Book(
                id = bookId,
                title = publication.title,
                author = publication.author,
                format = publication.format,
                contentHash = contentHash,
                sourceFileName = sourceFileName,
                managedFile = managedFile,
                warnings = publication.warnings,
            )

            try {
                database.transaction {
                    insertBook(database, book, relativeManagedFile)
                    insertDocument(database, bookId, publication)
                    insertImportRecord(
                        database = database,
                        source = source,
                        sourceFileName = sourceFileName,
                        contentHash = contentHash,
                        bookId = bookId,
                        outcome = ImportOutcome.IMPORTED,
                    )
                }
            } catch (failure: SQLException) {
                Files.deleteIfExists(managedFile)
                val concurrentlyImported = findBookByHash(database, contentHash)
                if (concurrentlyImported != null && failure.isConstraintViolation()) {
                    recordImport(
                        database = database,
                        source = source,
                        sourceFileName = sourceFileName,
                        contentHash = contentHash,
                        bookId = concurrentlyImported.id,
                        outcome = ImportOutcome.DUPLICATE,
                    )
                    return ImportResult.Imported(concurrentlyImported, duplicate = true)
                }
                throw failure
            }

            return ImportResult.Imported(book, duplicate = false)
        } catch (failure: PublicationImportException) {
            return failedImport(
                database,
                source,
                sourceFileName,
                contentHash,
                failure.code,
                failure.message ?: "The publication could not be imported",
            )
        } catch (failure: IllegalArgumentException) {
            return failedImport(
                database,
                source,
                sourceFileName,
                contentHash,
                "invalid-publication",
                failure.message ?: "The publication is invalid",
            )
        } catch (failure: IOException) {
            return failedImport(
                database,
                source,
                sourceFileName,
                contentHash,
                "file-operation-failed",
                "The publication could not be copied into the managed library",
            )
        } catch (failure: SQLException) {
            return failedImport(
                database,
                source,
                sourceFileName,
                contentHash,
                "library-write-failed",
                "The managed library could not save the publication",
            )
        } finally {
            stagingFile?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Synchronized
    override fun books(): List<Book> {
        checkOpen()
        val storageWasInitialized = connection != null
        val reconciliationWasPending = reconciliationPending
        val database = existingStorage() ?: return emptyList()
        if (storageWasInitialized && !reconciliationWasPending) {
            attemptOpportunisticReconciliation(database)
        }
        val books = mutableListOf<Book>()
        database.prepareStatement(
            """
            SELECT id, title, author, format, content_hash, source_file_name, managed_file
            FROM books
            ORDER BY imported_at, id
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { result ->
                while (result.next()) books += result.toBook()
            }
        }
        return books.map { it.copy(warnings = loadWarnings(database, it.id)) }
    }

    @Synchronized
    override fun document(bookId: BookId): BookDocument? {
        checkOpen()
        val database = existingStorage() ?: return null
        val book = findBook(database, bookId) ?: return null
        documentCache[bookId]?.let { return it }
        val anchorsByItem = loadAnchors(database, bookId)
        val spine = mutableListOf<SpineItem>()
        database.prepareStatement(
            """
            SELECT item_id, title, plain_text, sanitized_html, source_path
            FROM spine_items
            WHERE book_id = ?
            ORDER BY position
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                while (result.next()) {
                    spine += SpineItem(
                        id = SpineItemId(result.getString("item_id")),
                        title = result.getString("title"),
                        plainText = result.getString("plain_text"),
                        sanitizedHtml = SanitizedHtml(result.getString("sanitized_html")),
                        sourcePath = result.getString("source_path"),
                        anchors = anchorsByItem[result.getString("item_id")].orEmpty(),
                    )
                }
            }
        }
        if (spine.isEmpty()) return null
        val spineTargets = spine.mapNotNull { item -> item.sourcePath?.let { it to item.id } }.toMap()
        return BookDocument(
            bookId = book.id,
            title = book.title,
            author = book.author,
            format = book.format,
            spine = spine,
            tableOfContents = loadTableOfContents(database, bookId),
            richHtmlLoader = if (book.format == BookFormat.EPUB) {
                { item -> loadRichHtml(book, item, spineTargets) }
            } else {
                null
            },
            structuredContentLoader = if (book.format == BookFormat.EPUB) {
                { item ->
                    val html = item.sanitizedHtml.takeIf { it.value.isNotBlank() }
                        ?: loadRichHtml(book, item, spineTargets)
                    html?.let { PublicationContentExtractor.extract(item, it.value) }.orEmpty()
                }
            } else {
                null
            },
        ).also { document ->
            documentCache[bookId] = document
            while (documentCache.size > MAX_DOCUMENT_CACHE_ENTRIES) {
                documentCache.entries.iterator().run {
                    next()
                    remove()
                }
            }
        }
    }

    @Synchronized
    override fun currentBookId(): BookId? {
        checkOpen()
        val database = existingStorage() ?: return null
        database.prepareStatement("SELECT current_book_id FROM app_state WHERE singleton = 1").use { statement ->
            statement.executeQuery().use { result ->
                if (!result.next()) return null
                return result.getString(1)?.let(::BookId)
            }
        }
    }

    @Synchronized
    override fun selectBook(bookId: BookId) {
        checkOpen()
        val database = existingStorage() ?: throw IllegalArgumentException("The selected book does not exist")
        require(findBook(database, bookId) != null) { "The selected book does not exist" }
        database.transaction {
            database.prepareStatement("UPDATE app_state SET current_book_id = ? WHERE singleton = 1").use { statement ->
                statement.setString(1, bookId.value)
                statement.executeUpdate()
            }
        }
    }

    @Synchronized
    override fun progress(bookId: BookId): ReadingLocator? {
        checkOpen()
        val database = existingStorage() ?: return null
        database.prepareStatement(
            """
            SELECT spine_item_id, normalized_code_point_offset, content_ordinal, locator_version
            FROM progress
            WHERE book_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                if (!result.next()) return null
                return ReadingLocator(
                    spineItemId = SpineItemId(result.getString("spine_item_id")),
                    normalizedCodePointOffset = result.getLong("normalized_code_point_offset"),
                    contentOrdinal = result.getInt("content_ordinal"),
                    locatorVersion = result.getInt("locator_version"),
                )
            }
        }
    }

    @Synchronized
    override fun progressFractions(): Map<BookId, Double> {
        checkOpen()
        val database = existingStorage() ?: return emptyMap()
        val rows = mutableListOf<ProgressLengthRow>()
        database.prepareStatement(
            """
            SELECT s.book_id, s.position, s.item_id, length(s.plain_text) AS code_points,
                   p.spine_item_id, p.normalized_code_point_offset
            FROM spine_items s
            LEFT JOIN progress p ON p.book_id = s.book_id
            ORDER BY s.book_id, s.position
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { result ->
                while (result.next()) {
                    rows += ProgressLengthRow(
                        bookId = BookId(result.getString("book_id")),
                        itemId = SpineItemId(result.getString("item_id")),
                        codePoints = result.getLong("code_points"),
                        progressItemId = result.getString("spine_item_id")?.let(::SpineItemId),
                        progressOffset = result.getLong("normalized_code_point_offset"),
                    )
                }
            }
        }
        return rows.groupBy(ProgressLengthRow::bookId).mapValues { (_, bookRows) ->
            val total = bookRows.sumOf(ProgressLengthRow::codePoints)
            val progressItemId = bookRows.firstNotNullOfOrNull(ProgressLengthRow::progressItemId)
                ?: return@mapValues 0.0
            val targetIndex = bookRows.indexOfFirst { it.itemId == progressItemId }
            if (total <= 0 || targetIndex < 0) return@mapValues 0.0
            val preceding = bookRows.take(targetIndex).sumOf(ProgressLengthRow::codePoints)
            val offset = bookRows[targetIndex].progressOffset.coerceIn(0, bookRows[targetIndex].codePoints)
            ((preceding + offset).toDouble() / total).coerceIn(0.0, 1.0)
        }
    }

    @Synchronized
    override fun saveProgress(bookId: BookId, locator: ReadingLocator) {
        checkOpen()
        val database = existingStorage() ?: throw IllegalArgumentException("The selected book does not exist")
        database.transaction {
            database.prepareStatement(
                """
                INSERT INTO progress(
                    book_id, spine_item_id, normalized_code_point_offset, content_ordinal,
                    locator_version, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(book_id) DO UPDATE SET
                    spine_item_id = excluded.spine_item_id,
                    normalized_code_point_offset = excluded.normalized_code_point_offset,
                    content_ordinal = excluded.content_ordinal,
                    locator_version = excluded.locator_version,
                    updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, bookId.value)
                statement.setString(2, locator.spineItemId.value)
                statement.setLong(3, locator.normalizedCodePointOffset)
                statement.setInt(4, locator.contentOrdinal)
                statement.setInt(5, locator.locatorVersion)
                statement.setLong(6, System.currentTimeMillis())
                statement.executeUpdate()
            }
        }
    }

    @Synchronized
    override fun deleteBook(bookId: BookId): Boolean {
        checkOpen()
        val database = existingStorage() ?: return false
        return LibraryProcessLocks.acquireOperationExclusive(dataDirectory).use {
            reconcilePendingUnderExclusiveOperation(database)
            val book = findBook(database, bookId) ?: return false
            val managedFile = book.managedFile
            val stagedDeletion = stagingDirectory.resolve("delete-${bookId.value}-${UUID.randomUUID()}")
            var fileWasMoved = false

            try {
                if (Files.exists(managedFile)) {
                    moveAtomically(managedFile, stagedDeletion)
                    fileWasMoved = true
                }
                database.transaction {
                    database.prepareStatement("DELETE FROM books WHERE id = ?").use { statement ->
                        statement.setString(1, bookId.value)
                        check(statement.executeUpdate() == 1) { "The selected book disappeared during deletion" }
                    }
                }
            } catch (failure: Exception) {
                if (fileWasMoved && Files.exists(stagedDeletion)) {
                    runCatching { moveAtomically(stagedDeletion, managedFile) }
                }
                throw failure
            }

            runCatching { Files.deleteIfExists(stagedDeletion) }
            deleteTree(safeCacheDirectory(bookId))
            documentCache.remove(bookId)
            removeCachedHtml(bookId)
            true
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        val database = connection
        val lockLease = processLock
        connection = null
        processLock = null
        reconciliationPending = false
        closed = true
        richHtmlCache.clear()
        richHtmlCacheCharacters = 0
        documentCache.clear()

        var failure: Throwable? = null
        try {
            if (database != null) {
                runCatching {
                    database.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }
                }
                try {
                    database.close()
                } catch (caught: Throwable) {
                    failure = caught
                }
            }
        } finally {
            try {
                lockLease?.close()
            } catch (caught: Throwable) {
                failure?.addSuppressed(caught) ?: run { failure = caught }
            }
        }
        failure?.let { throw it }
    }

    private fun existingStorage(): Connection? {
        connection?.let { database ->
            retryPendingReconciliation(database)
            return database
        }
        return if (Files.isRegularFile(databasePath)) initializeStorage() else null
    }

    private fun ensureStorage(): Connection {
        connection?.let { database ->
            retryPendingReconciliation(database)
            return database
        }
        return initializeStorage()
    }

    private fun initializeStorage(): Connection {
        checkOpen()
        connection?.let { return it }
        return LibraryProcessLocks.acquireMigrationTargetShared(dataDirectory).use {
            check(!isUncommittedMigrationTarget(dataDirectory)) {
                "The managed library is an uncommitted migration target"
            }
            initializeStorageWithStableMigrationTarget()
        }
    }

    private fun initializeStorageWithStableMigrationTarget(): Connection {
        require(!Files.exists(dataDirectory) || Files.isDirectory(dataDirectory)) {
            "The managed library path is not a directory"
        }
        Files.createDirectories(dataDirectory)
        Files.createDirectories(booksDirectory)
        Files.createDirectories(stagingDirectory)
        Files.createDirectories(cacheDirectory)
        Files.createDirectories(backupsDirectory)

        val acquiredLock = LibraryProcessLocks.acquireShared(dataDirectory)
        var opened: Connection? = null
        try {
            Class.forName("org.sqlite.JDBC")
            LibraryProcessLocks.acquireSchemaExclusive(dataDirectory).use {
                opened = DriverManager.getConnection("jdbc:sqlite:${databasePath.toAbsolutePath()}")
                configure(checkNotNull(opened))
                migrateSchema(checkNotNull(opened))
            }
            val initialized = checkNotNull(opened)
            attemptOpportunisticReconciliation(initialized)
            processLock = acquiredLock
            connection = initialized
            return initialized
        } catch (failure: Throwable) {
            try {
                opened?.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            try {
                acquiredLock.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private fun retryPendingReconciliation(database: Connection) {
        if (!reconciliationPending) return
        attemptOpportunisticReconciliation(database)
    }

    private fun attemptOpportunisticReconciliation(database: Connection) {
        val reconciliationLease = LibraryProcessLocks.tryAcquireOperationExclusive(dataDirectory)
        if (reconciliationLease == null) {
            reconciliationPending = true
            return
        }
        reconciliationLease.use {
            reconcileInterruptedFileOperations(database)
            reconciliationPending = false
        }
    }

    private fun reconcilePendingUnderExclusiveOperation(database: Connection) {
        if (!reconciliationPending) return
        reconcileInterruptedFileOperations(database)
        reconciliationPending = false
    }

    private fun configure(database: Connection) {
        database.createStatement().use { statement ->
            statement.execute("PRAGMA busy_timeout = $BUSY_TIMEOUT_MILLIS")
            statement.execute("PRAGMA foreign_keys = ON")
            statement.executeQuery("PRAGMA journal_mode = WAL").use { it.next() }
        }
    }

    private fun migrateSchema(database: Connection) {
        val originalVersion = database.schemaVersion()
        require(originalVersion <= SQLITE_LIBRARY_SCHEMA_VERSION) {
            "Library schema $originalVersion is newer than supported schema $SQLITE_LIBRARY_SCHEMA_VERSION"
        }
        if (originalVersion in 1 until SQLITE_LIBRARY_SCHEMA_VERSION) {
            createMigrationBackup(database, originalVersion)
        }
        var version = originalVersion
        while (version < SQLITE_LIBRARY_SCHEMA_VERSION) {
            val targetVersion = version + 1
            database.transaction {
                when (targetVersion) {
                    1 -> createSchemaVersionOne(database)
                    2 -> createSchemaVersionTwo(database)
                    3 -> createSchemaVersionThree(database)
                    4 -> createSchemaVersionFour(database)
                    else -> error("Missing migration for schema version $targetVersion")
                }
                database.createStatement().use { it.execute("PRAGMA user_version = $targetVersion") }
            }
            version = targetVersion
        }
    }

    private fun createSchemaVersionOne(database: Connection) {
        val statements = listOf(
            """
            CREATE TABLE books(
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT,
                format TEXT NOT NULL,
                content_hash TEXT NOT NULL UNIQUE,
                source_file_name TEXT NOT NULL,
                managed_file TEXT NOT NULL UNIQUE,
                imported_at INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE spine_items(
                book_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                title TEXT,
                plain_text TEXT NOT NULL,
                sanitized_html TEXT NOT NULL,
                PRIMARY KEY(book_id, item_id),
                UNIQUE(book_id, position),
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
            )
            """,
            """
            CREATE TABLE toc_entries(
                book_id TEXT NOT NULL,
                path TEXT NOT NULL,
                parent_path TEXT,
                ordinal INTEGER NOT NULL,
                title TEXT NOT NULL,
                spine_item_id TEXT NOT NULL,
                PRIMARY KEY(book_id, path),
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE,
                FOREIGN KEY(book_id, spine_item_id)
                    REFERENCES spine_items(book_id, item_id) ON DELETE CASCADE
            )
            """,
            """
            CREATE TABLE book_warnings(
                book_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                warning TEXT NOT NULL,
                PRIMARY KEY(book_id, position),
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
            )
            """,
            """
            CREATE TABLE progress(
                book_id TEXT PRIMARY KEY,
                spine_item_id TEXT NOT NULL,
                normalized_code_point_offset INTEGER NOT NULL,
                locator_version INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                FOREIGN KEY(book_id, spine_item_id)
                    REFERENCES spine_items(book_id, item_id) ON DELETE CASCADE
            )
            """,
            """
            CREATE TABLE app_state(
                singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
                current_book_id TEXT,
                FOREIGN KEY(current_book_id) REFERENCES books(id) ON DELETE SET NULL
            )
            """,
            "INSERT INTO app_state(singleton, current_book_id) VALUES (1, NULL)",
        )
        database.createStatement().use { statement ->
            statements.forEach { statement.execute(it.trimIndent()) }
        }
    }

    private fun createSchemaVersionTwo(database: Connection) {
        database.createStatement().use { statement ->
            statement.execute(
                """
                CREATE TABLE import_records(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    book_id TEXT,
                    source_path TEXT,
                    source_file_name TEXT NOT NULL,
                    content_hash TEXT,
                    outcome TEXT NOT NULL,
                    error_code TEXT,
                    message TEXT,
                    imported_at INTEGER NOT NULL,
                    FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE SET NULL
                )
                """.trimIndent(),
            )
        }
    }

    private fun createSchemaVersionThree(database: Connection) {
        database.createStatement().use { statement ->
            if (!database.hasColumn("spine_items", "source_path")) {
                statement.execute("ALTER TABLE spine_items ADD COLUMN source_path TEXT")
            }
            if (!database.hasColumn("toc_entries", "normalized_code_point_offset")) {
                statement.execute(
                    "ALTER TABLE toc_entries ADD COLUMN normalized_code_point_offset INTEGER NOT NULL DEFAULT 0",
                )
            }
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS spine_anchors(
                    book_id TEXT NOT NULL,
                    spine_item_id TEXT NOT NULL,
                    fragment TEXT NOT NULL,
                    normalized_code_point_offset INTEGER NOT NULL,
                    PRIMARY KEY(book_id, spine_item_id, fragment),
                    FOREIGN KEY(book_id, spine_item_id)
                        REFERENCES spine_items(book_id, item_id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            statement.execute("ALTER TABLE import_records RENAME TO import_records_v2")
            statement.execute(
                """
                CREATE TABLE import_records(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    book_id TEXT,
                    source_path TEXT,
                    source_file_name TEXT NOT NULL,
                    content_hash TEXT,
                    outcome TEXT NOT NULL,
                    error_code TEXT,
                    message TEXT,
                    imported_at INTEGER NOT NULL,
                    FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            statement.execute(
                """
                INSERT INTO import_records(
                    id, book_id, source_path, source_file_name, content_hash,
                    outcome, error_code, message, imported_at
                )
                SELECT id, book_id, source_path, source_file_name, content_hash,
                       outcome, error_code, message, imported_at
                FROM import_records_v2
                """.trimIndent(),
            )
            statement.execute("DROP TABLE import_records_v2")
        }
    }

    private fun createSchemaVersionFour(database: Connection) {
        database.createStatement().use { statement ->
            if (!database.hasColumn("progress", "content_ordinal")) {
                statement.execute(
                    "ALTER TABLE progress ADD COLUMN content_ordinal INTEGER NOT NULL DEFAULT 0",
                )
            }
            statement.execute("UPDATE progress SET locator_version = 2 WHERE locator_version < 2")
        }
    }

    private fun createMigrationBackup(database: Connection, version: Int) {
        Files.createDirectories(backupsDirectory)
        database.createStatement().use { it.execute("PRAGMA wal_checkpoint(FULL)") }
        val backup = backupsDirectory.resolve(
            "library-v$version-${System.currentTimeMillis()}-${UUID.randomUUID()}.db",
        )
        val escapedPath = backup.toAbsolutePath().toString().replace("'", "''")
        database.createStatement().use { it.execute("VACUUM INTO '$escapedPath'") }
        retainRecentBackups()
    }

    private fun retainRecentBackups() {
        if (!Files.isDirectory(backupsDirectory)) return
        val backups = Files.list(backupsDirectory).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".db") }
                .sorted(compareByDescending<Path> { Files.getLastModifiedTime(it).toMillis() }.thenByDescending { it.fileName.toString() })
                .toList()
        }
        backups.drop(MAX_MIGRATION_BACKUPS).forEach { runCatching { Files.deleteIfExists(it) } }
    }

    private fun createStagingCopy(
        source: Path,
        sourceFileName: String,
        cancellationProbe: CancellationProbe,
    ): Path {
        val suffix = sourceFileName.substringAfterLast('.', missingDelimiterValue = "")
            .takeIf { it.isNotBlank() }
            ?.let { ".${it.lowercase()}" }
            ?: ".publication"
        val staging = Files.createTempFile(stagingDirectory, "import-", suffix)
        return try {
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(staging).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        cancellationProbe.checkCanceled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_MANAGED_SOURCE_BYTES) {
                            throw PublicationImportException(
                                "source-too-large",
                                "The publication exceeds the 200 MiB safety limit",
                            )
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
            staging
        } catch (failure: Exception) {
            Files.deleteIfExists(staging)
            throw failure
        }
    }

    private fun insertBook(database: Connection, book: Book, relativeManagedFile: String) {
        database.prepareStatement(
            """
            INSERT INTO books(
                id, title, author, format, content_hash, source_file_name, managed_file, imported_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, book.id.value)
            statement.setString(2, book.title)
            statement.setString(3, book.author)
            statement.setString(4, book.format.name)
            statement.setString(5, book.contentHash)
            statement.setString(6, book.sourceFileName)
            statement.setString(7, relativeManagedFile)
            statement.setLong(8, System.currentTimeMillis())
            statement.executeUpdate()
        }
    }

    private fun insertDocument(database: Connection, bookId: BookId, publication: ImportedPublication) {
        database.prepareStatement(
            """
            INSERT INTO spine_items(
                book_id, position, item_id, title, plain_text, sanitized_html, source_path
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            publication.spine.forEachIndexed { position, item ->
                statement.setString(1, bookId.value)
                statement.setInt(2, position)
                statement.setString(3, item.id.value)
                statement.setString(4, item.title)
                statement.setString(5, item.plainText)
                statement.setString(6, item.sanitizedHtml.value)
                statement.setString(7, item.sourcePath)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        database.prepareStatement(
            """
            INSERT INTO spine_anchors(
                book_id, spine_item_id, fragment, normalized_code_point_offset
            ) VALUES (?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            publication.spine.forEach { item ->
                item.anchors.forEach { (fragment, offset) ->
                    statement.setString(1, bookId.value)
                    statement.setString(2, item.id.value)
                    statement.setString(3, fragment)
                    statement.setLong(4, offset)
                    statement.addBatch()
                }
            }
            statement.executeBatch()
        }
        database.prepareStatement(
            "INSERT INTO book_warnings(book_id, position, warning) VALUES (?, ?, ?)",
        ).use { statement ->
            publication.warnings.forEachIndexed { position, warning ->
                statement.setString(1, bookId.value)
                statement.setInt(2, position)
                statement.setString(3, warning)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        insertTocEntries(database, bookId, parentPath = null, publication.tableOfContents)
    }

    private fun insertTocEntries(
        database: Connection,
        bookId: BookId,
        parentPath: String?,
        entries: List<TocEntry>,
    ) {
        entries.forEachIndexed { ordinal, entry ->
            val path = parentPath?.let { "$it/$ordinal" } ?: ordinal.toString()
            database.prepareStatement(
                """
                INSERT INTO toc_entries(
                    book_id, path, parent_path, ordinal, title, spine_item_id,
                    normalized_code_point_offset
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, bookId.value)
                statement.setString(2, path)
                statement.setString(3, parentPath)
                statement.setInt(4, ordinal)
                statement.setString(5, entry.title)
                statement.setString(6, entry.spineItemId.value)
                statement.setLong(7, entry.normalizedCodePointOffset)
                statement.executeUpdate()
            }
            insertTocEntries(database, bookId, path, entry.children)
        }
    }

    private fun loadTableOfContents(database: Connection, bookId: BookId): List<TocEntry> {
        val rows = mutableListOf<TocRow>()
        database.prepareStatement(
            """
            SELECT path, parent_path, ordinal, title, spine_item_id, normalized_code_point_offset
            FROM toc_entries
            WHERE book_id = ?
            ORDER BY parent_path, ordinal
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                while (result.next()) {
                    rows += TocRow(
                        path = result.getString("path"),
                        parentPath = result.getString("parent_path"),
                        ordinal = result.getInt("ordinal"),
                        title = result.getString("title"),
                        spineItemId = SpineItemId(result.getString("spine_item_id")),
                        normalizedCodePointOffset = result.getLong("normalized_code_point_offset"),
                    )
                }
            }
        }
        val childrenByParent = rows.groupBy { it.parentPath }
        fun build(parentPath: String?): List<TocEntry> = childrenByParent[parentPath]
            .orEmpty()
            .sortedBy { it.ordinal }
            .map { row ->
                TocEntry(
                    row.title,
                    row.spineItemId,
                    build(row.path),
                    row.normalizedCodePointOffset,
                )
            }
        return build(null)
    }

    private fun loadAnchors(database: Connection, bookId: BookId): Map<String, Map<String, Long>> =
        database.prepareStatement(
            """
            SELECT spine_item_id, fragment, normalized_code_point_offset
            FROM spine_anchors
            WHERE book_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                val anchors = mutableMapOf<String, MutableMap<String, Long>>()
                while (result.next()) {
                    anchors.getOrPut(result.getString("spine_item_id"), ::linkedMapOf)[result.getString("fragment")] =
                        result.getLong("normalized_code_point_offset")
                }
                anchors
            }
        }

    private fun loadRichHtml(
        book: Book,
        item: SpineItem,
        spineTargets: Map<String, SpineItemId>,
    ): SanitizedHtml? = synchronized(this) {
        checkOpen()
        val sourcePath = item.sourcePath ?: return@synchronized null
        val key = ChapterCacheKey(book.id, item.id)
        richHtmlCache[key]?.let { return@synchronized it }
        val rendered = runCatching {
            val limits = renderLimits
            EpubArchive.open(book.managedFile, limits).use { archive ->
                val sanitizer = PublicationHtmlSanitizer(
                    archive = archive,
                    warnings = mutableListOf(),
                    limits = limits,
                    cancellationProbe = CancellationProbe.NONE,
                    spineTargets = spineTargets,
                )
                sanitizer.sanitize(sourcePath, archive.read(sourcePath, MAX_RENDERED_CHAPTER_SOURCE_BYTES)).html
            }
        }.getOrNull() ?: return@synchronized null
        if (rendered.value.length.toLong() > MAX_RICH_HTML_CACHE_CHARACTERS) return@synchronized null
        richHtmlCache[key] = rendered
        richHtmlCacheCharacters += rendered.value.length
        evictRichHtmlCache()
        rendered
    }

    private fun evictRichHtmlCache() {
        val iterator = richHtmlCache.entries.iterator()
        while (richHtmlCacheCharacters > MAX_RICH_HTML_CACHE_CHARACTERS && iterator.hasNext()) {
            val removed = iterator.next()
            richHtmlCacheCharacters -= removed.value.value.length
            iterator.remove()
        }
    }

    private fun removeCachedHtml(bookId: BookId) {
        val iterator = richHtmlCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.bookId == bookId) {
                richHtmlCacheCharacters -= entry.value.value.length
                iterator.remove()
            }
        }
    }

    private fun findBook(database: Connection, bookId: BookId): Book? =
        database.prepareStatement(
            """
            SELECT id, title, author, format, content_hash, source_file_name, managed_file
            FROM books
            WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                if (!result.next()) null else result.toBook().copy(warnings = loadWarnings(database, bookId))
            }
        }

    private fun findBookByHash(database: Connection, contentHash: String): Book? =
        database.prepareStatement(
            """
            SELECT id, title, author, format, content_hash, source_file_name, managed_file
            FROM books
            WHERE content_hash = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, contentHash)
            statement.executeQuery().use { result ->
                if (!result.next()) null else {
                    val book = result.toBook()
                    book.copy(warnings = loadWarnings(database, book.id))
                }
            }
        }

    private fun loadWarnings(database: Connection, bookId: BookId): List<String> =
        database.prepareStatement(
            "SELECT warning FROM book_warnings WHERE book_id = ? ORDER BY position",
        ).use { statement ->
            statement.setString(1, bookId.value)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) add(result.getString(1))
                }
            }
        }

    private fun ResultSet.toBook(): Book {
        val relativeManagedFile = Path.of(getString("managed_file"))
        require(!relativeManagedFile.isAbsolute) { "A managed publication path must be relative" }
        val managedFile = dataDirectory.resolve(relativeManagedFile).normalize()
        require(managedFile.startsWith(booksDirectory) && managedFile.parent == booksDirectory) {
            "A managed publication path must stay inside the books directory"
        }
        val rawId = getString("id")
        require(runCatching { UUID.fromString(rawId) }.isSuccess) { "A persisted book ID must be a UUID" }
        return Book(
            id = BookId(rawId),
            title = getString("title"),
            author = getString("author"),
            format = BookFormat.valueOf(getString("format")),
            contentHash = getString("content_hash"),
            sourceFileName = getString("source_file_name"),
            managedFile = managedFile,
        )
    }

    private fun safeCacheDirectory(bookId: BookId): Path {
        val target = cacheDirectory.resolve(bookId.value).normalize()
        require(target.startsWith(cacheDirectory) && target.parent == cacheDirectory) {
            "A book cache path must stay inside the cache directory"
        }
        return target
    }

    private fun failedImport(
        database: Connection,
        source: Path,
        sourceFileName: String,
        contentHash: String?,
        code: String,
        message: String,
    ): ImportResult.Failed {
        runCatching {
            recordImport(
                database = database,
                source = source,
                sourceFileName = sourceFileName,
                contentHash = contentHash,
                bookId = null,
                outcome = ImportOutcome.FAILED,
                errorCode = code,
                message = message,
            )
        }
        return ImportResult.Failed(sourceFileName, code, message)
    }

    private fun recordImport(
        database: Connection,
        source: Path,
        sourceFileName: String,
        contentHash: String?,
        bookId: BookId?,
        outcome: ImportOutcome,
        errorCode: String? = null,
        message: String? = null,
    ) {
        database.transaction {
            insertImportRecord(
                database,
                source,
                sourceFileName,
                contentHash,
                bookId,
                outcome,
                errorCode,
                message,
            )
        }
    }

    private fun insertImportRecord(
        database: Connection,
        source: Path,
        sourceFileName: String,
        contentHash: String?,
        bookId: BookId?,
        outcome: ImportOutcome,
        errorCode: String? = null,
        message: String? = null,
    ) {
        database.prepareStatement(
            """
            INSERT INTO import_records(
                book_id, source_path, source_file_name, content_hash,
                outcome, error_code, message, imported_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, bookId?.value)
            statement.setString(2, source.toAbsolutePath().normalize().toString())
            statement.setString(3, sourceFileName)
            statement.setString(4, contentHash)
            statement.setString(5, outcome.name)
            statement.setString(6, errorCode)
            statement.setString(7, message)
            statement.setLong(8, System.currentTimeMillis())
            statement.executeUpdate()
        }
    }

    private fun reconcileInterruptedFileOperations(database: Connection) {
        if (Files.isDirectory(stagingDirectory)) {
            Files.list(stagingDirectory).use { stream -> stream.toList() }
                .forEach { staged -> reconcileStagedEntry(database, staged) }
        }

        val referencedFiles = database.prepareStatement("SELECT managed_file FROM books").use { statement ->
            statement.executeQuery().use { result ->
                buildSet {
                    while (result.next()) add(dataDirectory.resolve(result.getString(1)).normalize())
                }
            }
        }
        if (Files.isDirectory(booksDirectory)) {
            Files.list(booksDirectory).use { stream -> stream.toList() }
                .filter { it !in referencedFiles }
                .forEach(::deleteTree)
        }
    }

    private fun reconcileStagedEntry(database: Connection, staged: Path) {
        val name = staged.fileName.toString()
        val rawBookId = DELETE_STAGING_NAME.matchEntire(name)?.groupValues?.get(1)
        val bookId = rawBookId?.let { runCatching { BookId(it) }.getOrNull() }
        val book = bookId?.let { findBook(database, it) }
        if (book != null && !Files.exists(book.managedFile)) {
            runCatching { moveAtomically(staged, book.managedFile) }
        } else {
            deleteTree(staged)
        }
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun checkOpen() {
        check(!closed) { "The managed library is closed" }
    }

    companion object {
        fun open(dataDirectory: Path): SqliteManagedLibrary =
            open(dataDirectory, PublicationImporters.default())

        internal fun create(dataDirectory: Path): SqliteManagedLibrary =
            open(dataDirectory).also { it.initializeStorage() }

        internal fun open(
            dataDirectory: Path,
            publicationImporter: PublicationImporter,
            renderLimits: PublicationImportLimits = PublicationImportLimits(),
        ): SqliteManagedLibrary = SqliteManagedLibrary(
            dataDirectory = dataDirectory.toAbsolutePath().normalize(),
            publicationImporter = publicationImporter,
            renderLimits = renderLimits,
        )
    }
}

private data class TocRow(
    val path: String,
    val parentPath: String?,
    val ordinal: Int,
    val title: String,
    val spineItemId: SpineItemId,
    val normalizedCodePointOffset: Long,
)

private data class ChapterCacheKey(
    val bookId: BookId,
    val spineItemId: SpineItemId,
)

private data class ProgressLengthRow(
    val bookId: BookId,
    val itemId: SpineItemId,
    val codePoints: Long,
    val progressItemId: SpineItemId?,
    val progressOffset: Long,
)

private enum class ImportOutcome {
    IMPORTED,
    DUPLICATE,
    FAILED,
}

private val BookFormat.fileExtension: String
    get() = when (this) {
        BookFormat.EPUB -> "epub"
        BookFormat.TXT -> "txt"
    }

private inline fun <T> Connection.transaction(block: () -> T): T {
    val previousAutoCommit = autoCommit
    autoCommit = false
    return try {
        val result = block()
        commit()
        result
    } catch (failure: Throwable) {
        runCatching { rollback() }
        throw failure
    } finally {
        autoCommit = previousAutoCommit
    }
}

private fun Connection.schemaVersion(): Int = createStatement().use { statement ->
    statement.executeQuery("PRAGMA user_version").use { result ->
        result.next()
        result.getInt(1)
    }
}

private fun Connection.hasColumn(table: String, column: String): Boolean =
    createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($table)").use { result ->
            while (result.next()) {
                if (result.getString("name") == column) return true
            }
            false
        }
    }

private fun moveAtomically(source: Path, target: Path) {
    Files.createDirectories(target.parent)
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target)
    }
}

private fun SQLException.isConstraintViolation(): Boolean =
    errorCode == 19 || message?.contains("constraint", ignoreCase = true) == true

internal const val SQLITE_LIBRARY_DATABASE_FILE_NAME = "library.db"
internal const val SQLITE_LIBRARY_SCHEMA_VERSION = 4
private const val BUSY_TIMEOUT_MILLIS = 5_000
private const val MAX_MIGRATION_BACKUPS = 3
private const val MAX_RENDERED_CHAPTER_SOURCE_BYTES = 64L * 1024 * 1024
private const val MAX_RICH_HTML_CACHE_CHARACTERS = 64L * 1024 * 1024
private const val MAX_MANAGED_SOURCE_BYTES = 200L * 1024 * 1024
private const val MAX_DOCUMENT_CACHE_ENTRIES = 3
private val DELETE_STAGING_NAME = Regex("delete-([0-9a-fA-F-]{36})-[0-9a-fA-F-]{36}")
