package com.dlin.focusaide.application

import com.dlin.focusaide.domain.Book
import com.dlin.focusaide.domain.BookDocument
import com.dlin.focusaide.domain.BookId
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSession
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.domain.TocEntry
import com.dlin.focusaide.domain.precedes
import com.dlin.focusaide.library.ManagedLibrary
import com.dlin.focusaide.library.LibraryDirectoryMigrationResult
import com.dlin.focusaide.library.ManagedLibraryDirectoryMigrator
import com.dlin.focusaide.library.SqliteManagedLibrary
import com.dlin.focusaide.library.SQLITE_LIBRARY_DATABASE_FILE_NAME
import com.dlin.focusaide.library.resolveMigratedLibrary
import com.dlin.focusaide.library.isValidManagedLibraryDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

@JvmInline
value class WindowId(val value: String)

data class SurfaceCapabilities(
    val editorAvailable: Boolean,
    val richRenderingAvailable: Boolean,
)

enum class NavigationDirection {
    PREVIOUS,
    NEXT,
}

sealed interface ReadingIntent {
    data class ImportBooks(
        val sources: List<Path>,
        val cancellationProbe: CancellationProbe = CancellationProbe.NONE,
        val textEncodingOverrides: Map<Path, String> = emptyMap(),
    ) : ReadingIntent
    data class SelectBook(val bookId: BookId) : ReadingIntent
    data class SelectSurface(val surface: ReadingSurface) : ReadingIntent
    data class Show(
        val windowId: WindowId,
        val requestedSurface: ReadingSurface? = null,
        val capabilities: SurfaceCapabilities,
    ) : ReadingIntent

    data class Navigate(
        val windowId: WindowId,
        val direction: NavigationDirection,
    ) : ReadingIntent

    data class Dismiss(val windowId: WindowId) : ReadingIntent
    data class JumpTo(
        val windowId: WindowId,
        val spineItemId: SpineItemId,
        val fragment: String? = null,
        val normalizedCodePointOffset: Long? = null,
    ) : ReadingIntent
    data class MigrateDataDirectory(
        val targetDirectory: Path,
        val cancellationProbe: CancellationProbe = CancellationProbe.NONE,
    ) : ReadingIntent
    data class UseExistingDataDirectory(
        val targetDirectory: Path,
        val cancellationProbe: CancellationProbe = CancellationProbe.NONE,
    ) : ReadingIntent
    data class ToolWindowViewportChanged(
        val windowId: WindowId,
        val locator: ReadingLocator,
    ) : ReadingIntent
    data class DocumentationViewportChanged(
        val windowId: WindowId,
        val locator: ReadingLocator,
    ) : ReadingIntent
    data class LimitVisibleSlice(
        val windowId: WindowId,
        val visibleCodePoints: Int,
    ) : ReadingIntent
    data class UpdateDynamicSlice(
        val windowId: WindowId,
        val endExclusive: ReadingLocator,
        val previousPageStart: ReadingLocator?,
    ) : ReadingIntent

    data object FlushProgress : ReadingIntent
    data object RefreshLibrary : ReadingIntent
    data object HideAll : ReadingIntent
    data object ApplicationDeactivated : ReadingIntent
    data class DeleteBook(val bookId: BookId) : ReadingIntent
}

sealed interface ReadingOutcome {
    data class ImportCompleted(val results: List<ImportResult>) : ReadingOutcome
    data class Presented(val presentation: WindowPresentation) : ReadingOutcome
    data class StateChanged(val state: ReadingApplicationState) : ReadingOutcome
    data class DataDirectoryMigrated(
        val activeDirectory: Path,
        val leftoverDirectory: Path?,
    ) : ReadingOutcome

    data class DataDirectoryConflict(val existingDirectory: Path) : ReadingOutcome
    data class Rejected(val code: String, val message: String) : ReadingOutcome {
        val requiresBookSelection: Boolean
            get() = code == NO_ACTIVE_BOOK

        companion object {
            const val NO_ACTIVE_BOOK = "no-active-book"
        }
    }
}

data class WindowPresentation(
    val windowId: WindowId,
    val requestedSurface: ReadingSurface,
    val actualSurface: ReadingSurface,
    val slice: ReadingSlice,
)

data class ReadingApplicationState(
    val books: List<Book>,
    val session: ReadingSession?,
    val tableOfContents: List<TocEntry>,
    val selectedSurface: ReadingSurface,
    val presentations: Map<WindowId, WindowPresentation>,
    val dataDirectory: Path = Path.of(""),
    val bookProgress: Map<BookId, Double> = emptyMap(),
    val libraryAvailable: Boolean = true,
)

private class DynamicPaginationState {
    val history = ArrayDeque<ReadingLocator>()
    var reconstructedPrevious: ReadingLocator? = null
        private set
    var hasReconstructedPrevious: Boolean = false
        private set

    fun recordReconstruction(locator: ReadingLocator?) {
        reconstructedPrevious = locator
        hasReconstructedPrevious = true
    }

    fun clearReconstruction() {
        reconstructedPrevious = null
        hasReconstructedPrevious = false
    }
}

class ReadingApplication private constructor(
    private var library: ManagedLibrary,
    private var dataDirectory: Path,
    private val directoryMigrator: ManagedLibraryDirectoryMigrator,
    private var allowCreateWhenMissing: Boolean,
) : AutoCloseable {
    private var progressPending = false
    private var pendingProgressWhileUnavailable: ReadingSession? = null
    private var libraryAccessPaused = false
    private val dynamicPagination = mutableMapOf<WindowId, DynamicPaginationState>()
    private val exclusiveOperation = AtomicBoolean(false)
    @Volatile
    private var currentState: ReadingApplicationState

    init {
        currentState = if (!allowCreateWhenMissing && !hasLibraryDatabase()) {
            libraryAccessPaused = true
            unavailableState(ReadingSurface.DOCUMENTATION_POPUP)
        } else {
            runCatching { reloadState(ReadingSurface.DOCUMENTATION_POPUP) }
                .getOrElse {
                    libraryAccessPaused = true
                    unavailableState(ReadingSurface.DOCUMENTATION_POPUP)
                }
        }
    }

    fun handle(intent: ReadingIntent): ReadingOutcome = when (intent) {
        is ReadingIntent.ImportBooks -> if (ensureLibraryAvailable()) {
            runExclusiveOperation { importBooks(intent) }
        } else {
            libraryUnavailable()
        }
        is ReadingIntent.MigrateDataDirectory -> runExclusiveOperation { migrateDataDirectory(intent) }
        is ReadingIntent.UseExistingDataDirectory -> runExclusiveOperation { useExistingDataDirectory(intent) }
        ReadingIntent.HideAll,
        ReadingIntent.ApplicationDeactivated,
        -> synchronized(this) { hideAll() }
        is ReadingIntent.Dismiss -> synchronized(this) { dismiss(intent.windowId) }
        is ReadingIntent.SelectSurface -> synchronized(this) { changeSurface(intent.surface) }
        is ReadingIntent.LimitVisibleSlice -> synchronized(this) { limitVisibleSlice(intent) }
        is ReadingIntent.UpdateDynamicSlice -> synchronized(this) { updateDynamicSlice(intent) }
        else -> synchronized(this) {
            if (!ensureLibraryAvailable()) {
                libraryUnavailable()
            } else if (exclusiveOperation.get()) {
                ReadingOutcome.Rejected("operation-in-progress", "A library operation is still in progress")
            } else {
                handleAvailable(intent)
            }
        }
    }

    @Synchronized
    fun state(): ReadingApplicationState = currentState

    @Synchronized
    override fun close() {
        var failure: Throwable? = null
        if (!libraryAccessPaused) {
            try {
                flushProgress()
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        try {
            library.close()
        } catch (caught: Throwable) {
            failure?.addSuppressed(caught) ?: run { failure = caught }
        }
        failure?.let { throw it }
    }

    private fun importBooks(intent: ReadingIntent.ImportBooks): ReadingOutcome {
        synchronized(this) { flushProgress() }
        val results = mutableListOf<ImportResult>()
        try {
            intent.sources.forEach { source ->
                intent.cancellationProbe.checkCanceled()
                results +=
                    library.importBook(
                        source = source,
                        cancellationProbe = intent.cancellationProbe,
                        textEncodingOverride = intent.textEncodingOverrides[source],
                    )
            }
        } finally {
            if (Files.isRegularFile(dataDirectory.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))) {
                allowCreateWhenMissing = false
            }
            val books = runCatching { library.books() }.getOrElse {
                pauseLibraryAccess()
                emptyList()
            }
            synchronized(this) {
                currentState = currentState.copy(
                    books = books,
                    bookProgress = if (libraryAccessPaused) emptyMap() else progressFor(books),
                    libraryAvailable = !libraryAccessPaused,
                )
            }
        }
        return ReadingOutcome.ImportCompleted(results)
    }

    private fun handleAvailable(intent: ReadingIntent): ReadingOutcome = when (intent) {
        is ReadingIntent.SelectBook -> selectBook(intent.bookId)
        is ReadingIntent.Show -> show(intent)
        is ReadingIntent.Navigate -> navigate(intent)
        is ReadingIntent.JumpTo -> jumpTo(intent)
        is ReadingIntent.ToolWindowViewportChanged -> toolWindowViewportChanged(intent)
        is ReadingIntent.DocumentationViewportChanged -> documentationViewportChanged(intent)
        is ReadingIntent.LimitVisibleSlice -> limitVisibleSlice(intent)
        is ReadingIntent.UpdateDynamicSlice -> updateDynamicSlice(intent)
        ReadingIntent.FlushProgress -> flushProgress()
        ReadingIntent.RefreshLibrary -> refreshLibrary()
        is ReadingIntent.DeleteBook -> deleteBook(intent.bookId)
        is ReadingIntent.Dismiss -> dismiss(intent.windowId)
        is ReadingIntent.SelectSurface -> changeSurface(intent.surface)
        ReadingIntent.HideAll,
        ReadingIntent.ApplicationDeactivated,
        -> hideAll()
        is ReadingIntent.ImportBooks,
        is ReadingIntent.MigrateDataDirectory,
        is ReadingIntent.UseExistingDataDirectory,
        -> error("Long-running intents are dispatched outside the application-state lock")
    }

    private fun runExclusiveOperation(operation: () -> ReadingOutcome): ReadingOutcome {
        val acquired = synchronized(this) { exclusiveOperation.compareAndSet(false, true) }
        if (!acquired) {
            return ReadingOutcome.Rejected("operation-in-progress", "A library operation is still in progress")
        }
        return try {
            operation()
        } finally {
            exclusiveOperation.set(false)
        }
    }

    private fun selectBook(bookId: BookId): ReadingOutcome {
        flushProgress()
        dynamicPagination.clear()
        val document = library.document(bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The selected book is unavailable")
        library.selectBook(bookId)
        val locator = library.progress(bookId) ?: document.startLocator()
        currentState = currentState.copy(
            session = ReadingSession(bookId, locator),
            tableOfContents = document.tableOfContents,
            presentations = emptyMap(),
        )
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun changeSurface(surface: ReadingSurface): ReadingOutcome {
        currentState = currentState.copy(selectedSurface = surface)
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun show(intent: ReadingIntent.Show): ReadingOutcome {
        val session = currentState.session
            ?: return ReadingOutcome.Rejected(ReadingOutcome.Rejected.NO_ACTIVE_BOOK, "Select a book before reading")
        val document = library.document(session.bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The active book is unavailable")
        val requested = intent.requestedSurface ?: currentState.selectedSurface
        if (requested == ReadingSurface.DISPERSED_COMMENTS && !intent.capabilities.editorAvailable) {
            return ReadingOutcome.Rejected("unsupported-editor", "Dispersed Comments requires a text editor")
        }
        val actual = when {
            requested.requiresEditor && !intent.capabilities.editorAvailable -> ReadingSurface.STATUS_BAR
            else -> requested
        }
        val slice = document.sliceFrom(session.locator, actual)
            ?: return ReadingOutcome.Rejected("end-of-book", "No readable content is available")
        val presentation = WindowPresentation(intent.windowId, requested, actual, slice)
        val retainedPresentations = if (actual == ReadingSurface.DISPERSED_COMMENTS) {
            currentState.presentations.filterValues { it.actualSurface != ReadingSurface.DISPERSED_COMMENTS }
        } else {
            currentState.presentations
        }
        currentState = currentState.copy(
            selectedSurface = requested,
            presentations = retainedPresentations + (intent.windowId to presentation),
        )
        if (actual == ReadingSurface.DISPERSED_COMMENTS) {
            library.saveProgress(session.bookId, slice.startInclusive)
            progressPending = false
        }
        return ReadingOutcome.Presented(presentation)
    }

    private fun navigate(intent: ReadingIntent.Navigate): ReadingOutcome {
        val currentPresentation = currentState.presentations[intent.windowId]
            ?: return ReadingOutcome.Rejected("not-visible", "Show the reader before navigating")
        val session = currentState.session
            ?: return ReadingOutcome.Rejected(ReadingOutcome.Rejected.NO_ACTIVE_BOOK, "Select a book before reading")
        val document = library.document(session.bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The active book is unavailable")
        val dynamic = currentPresentation.actualSurface == ReadingSurface.DISPERSED_COMMENTS
        val dynamicState = if (dynamic) dynamicPagination.getOrPut(intent.windowId, ::DynamicPaginationState) else null
        val newLocator = when (intent.direction) {
            NavigationDirection.NEXT -> document.normalize(currentPresentation.slice.endExclusive)?.also {
                dynamicState?.history?.addLast(currentPresentation.slice.startInclusive)
            }
            NavigationDirection.PREVIOUS -> if (dynamicState?.history?.isNotEmpty() == true) {
                dynamicState.history.removeLast()
            } else if (dynamicState?.hasReconstructedPrevious == true) {
                dynamicState.reconstructedPrevious
            } else {
                val measuredTarget = if (dynamic) {
                    (currentPresentation.slice.endExclusive.normalizedCodePointOffset -
                        currentPresentation.slice.startInclusive.normalizedCodePointOffset)
                        .coerceAtLeast(1)
                        .coerceAtMost(Int.MAX_VALUE.toLong())
                        .toInt()
                } else {
                    currentPresentation.actualSurface.targetCodePoints
                }
                document.previousStart(
                    currentPresentation.slice.startInclusive,
                    currentPresentation.actualSurface,
                    measuredTarget,
                )
            }
        } ?: return ReadingOutcome.Rejected("boundary", "There is no more content in that direction")
        dynamicState?.clearReconstruction()
        library.saveProgress(session.bookId, newLocator)
        progressPending = false
        val updatedSession = session.copy(locator = newLocator)
        val refreshed = currentState.presentations.mapValues { (_, presentation) ->
            val slice = document.sliceFrom(newLocator, presentation.actualSurface)
                ?: presentation.slice
            val positionedSlice = if (
                intent.direction == NavigationDirection.PREVIOUS &&
                presentation.actualSurface == ReadingSurface.COMPLETION_POPUP
            ) {
                slice.copy(initialViewportFraction = 1.0)
            } else {
                slice
            }
            presentation.copy(slice = positionedSlice)
        }
        currentState = currentState.copy(
            session = updatedSession,
            presentations = refreshed,
            bookProgress = currentState.bookProgress + (session.bookId to document.progressAt(newLocator)),
        )
        return ReadingOutcome.Presented(refreshed.getValue(intent.windowId))
    }

    private fun dismiss(windowId: WindowId): ReadingOutcome {
        dynamicPagination[windowId]?.clearReconstruction()
        currentState = currentState.copy(presentations = currentState.presentations - windowId)
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun jumpTo(intent: ReadingIntent.JumpTo): ReadingOutcome {
        val session = currentState.session
            ?: return ReadingOutcome.Rejected(ReadingOutcome.Rejected.NO_ACTIVE_BOOK, "Select a book before reading")
        val document = library.document(session.bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The active book is unavailable")
        val spineIndex = document.spineIndex(intent.spineItemId)
        if (spineIndex < 0) {
            return ReadingOutcome.Rejected("chapter-not-found", "The selected chapter is unavailable")
        }
        val item = document.spine[spineIndex]
        val itemLength = item.plainText.codePointCount(0, item.plainText.length).toLong()
        val requestedOffset = intent.normalizedCodePointOffset
            ?: intent.fragment?.let(item.anchors::get)
            ?: 0L
        val locator = ReadingLocator(intent.spineItemId, requestedOffset.coerceIn(0, itemLength))
        dynamicPagination.clear()
        library.saveProgress(session.bookId, locator)
        progressPending = false
        val refreshed = currentState.presentations.mapValues { (_, presentation) ->
            val slice = document.sliceFrom(locator, presentation.actualSurface)
                ?: presentation.slice
            presentation.copy(slice = slice)
        }
        currentState = currentState.copy(
            session = session.copy(locator = locator),
            presentations = refreshed,
            bookProgress = currentState.bookProgress + (session.bookId to document.progressAt(locator)),
        )
        val presentation = refreshed[intent.windowId]
        return if (presentation == null) {
            ReadingOutcome.StateChanged(currentState)
        } else {
            ReadingOutcome.Presented(presentation)
        }
    }

    private fun hideAll(): ReadingOutcome {
        dynamicPagination.clear()
        currentState = currentState.copy(presentations = emptyMap())
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun migrateDataDirectory(intent: ReadingIntent.MigrateDataDirectory): ReadingOutcome {
        if (libraryAccessPaused) ensureLibraryAvailable()
        val source = dataDirectory.toAbsolutePath().normalize()
        val target = intent.targetDirectory.toAbsolutePath().normalize()
        if (source == target) {
            return ReadingOutcome.Rejected("same-directory", "The target is already the active library directory")
        }

        val targetState = inspectTargetDirectory(target)
        val sourceCanBeAbandoned = libraryAccessPaused || (!Files.exists(source) && currentState.books.isEmpty())
        if (sourceCanBeAbandoned) {
            return when (targetState) {
                TargetDirectoryState.EMPTY_OR_MISSING -> activateEmptyDataDirectory(target, intent.cancellationProbe)
                TargetDirectoryState.EXISTING_LIBRARY -> ReadingOutcome.DataDirectoryConflict(target)
                TargetDirectoryState.UNAVAILABLE -> ReadingOutcome.Rejected(
                    "target-not-empty",
                    "The target directory is unavailable or is not an empty FocusAide library directory",
                )
            }
        }

        intent.cancellationProbe.checkCanceled()
        flushProgress()
        intent.cancellationProbe.checkCanceled()
        library.close()
        return try {
            when (
                val migration = directoryMigrator.migrate(
                    source,
                    target,
                    intent.cancellationProbe,
                )
                ) {
                is LibraryDirectoryMigrationResult.Succeeded -> {
                    val selectedSurface = currentState.selectedSurface
                    val candidate = SqliteManagedLibrary.open(migration.activeDirectory)
                    try {
                        activateCandidateLibrary(candidate, migration.activeDirectory, selectedSurface)
                    } catch (_: Exception) {
                        pauseAtCommittedLibrary(migration.activeDirectory, selectedSurface)
                    }
                    ReadingOutcome.DataDirectoryMigrated(
                        activeDirectory = migration.activeDirectory,
                        leftoverDirectory = migration.leftoverDirectory,
                    )
                }
                is LibraryDirectoryMigrationResult.ExistingLibraryConflict -> {
                    restoreSourceLibrary(source)
                    ReadingOutcome.DataDirectoryConflict(migration.existingDirectory)
                }
                is LibraryDirectoryMigrationResult.Failed -> {
                    restoreSourceLibrary(source)
                    ReadingOutcome.Rejected(migration.code, migration.message)
                }
            }
        } catch (cancellation: CancellationException) {
            restoreSourceLibrary(source)
            throw cancellation
        } catch (_: Exception) {
            restoreSourceLibrary(source)
            ReadingOutcome.Rejected("migration-failed", "The library could not be migrated safely")
        }
    }

    private fun activateEmptyDataDirectory(
        target: Path,
        cancellationProbe: CancellationProbe,
    ): ReadingOutcome {
        val source = dataDirectory
        val selectedSurface = currentState.selectedSurface
        cancellationProbe.checkCanceled()
        if (!libraryAccessPaused) flushProgress()
        library.close()
        return try {
            cancellationProbe.checkCanceled()
            val created = SqliteManagedLibrary.create(target)
            activateCandidateLibrary(created, target, selectedSurface)
            ReadingOutcome.DataDirectoryMigrated(target, leftoverDirectory = null)
        } catch (cancellation: CancellationException) {
            restoreSourceLibrary(source)
            throw cancellation
        } catch (_: Exception) {
            restoreSourceLibrary(source)
            ReadingOutcome.Rejected("target-unavailable", "The target library directory could not be created")
        }
    }

    private fun useExistingDataDirectory(intent: ReadingIntent.UseExistingDataDirectory): ReadingOutcome {
        val source = dataDirectory.toAbsolutePath().normalize()
        val target = intent.targetDirectory.toAbsolutePath().normalize()
        if (source == target) {
            return ReadingOutcome.Rejected("same-directory", "The target is already the active library directory")
        }
        if (!isValidManagedLibraryDirectory(target, intent.cancellationProbe)) {
            return ReadingOutcome.Rejected("target-invalid", "The selected directory is not a valid FocusAide library")
        }

        intent.cancellationProbe.checkCanceled()
        if (!libraryAccessPaused) flushProgress()
        library.close()
        var candidate: SqliteManagedLibrary? = null
        return try {
            intent.cancellationProbe.checkCanceled()
            candidate = SqliteManagedLibrary.open(target)
            activateCandidateLibrary(candidate, target, currentState.selectedSurface)
            candidate = null
            ReadingOutcome.DataDirectoryMigrated(target, leftoverDirectory = null)
        } catch (cancellation: CancellationException) {
            candidate?.close()
            restoreSourceLibrary(source)
            throw cancellation
        } catch (_: Exception) {
            candidate?.close()
            restoreSourceLibrary(source)
            ReadingOutcome.Rejected("target-invalid", "The selected directory is not a valid FocusAide library")
        }
    }

    private fun toolWindowViewportChanged(
        intent: ReadingIntent.ToolWindowViewportChanged,
    ): ReadingOutcome = viewportChanged(
        windowId = intent.windowId,
        requestedLocator = intent.locator,
        expectedSurface = ReadingSurface.TOOL_WINDOW,
        saveImmediately = false,
    )

    private fun documentationViewportChanged(
        intent: ReadingIntent.DocumentationViewportChanged,
    ): ReadingOutcome = viewportChanged(
        windowId = intent.windowId,
        requestedLocator = intent.locator,
        expectedSurface = ReadingSurface.DOCUMENTATION_POPUP,
        saveImmediately = true,
    )

    private fun viewportChanged(
        windowId: WindowId,
        requestedLocator: ReadingLocator,
        expectedSurface: ReadingSurface,
        saveImmediately: Boolean,
    ): ReadingOutcome {
        val presentation = currentState.presentations[windowId]
            ?: return ReadingOutcome.Rejected("not-visible", "Show the reader before updating its viewport")
        if (presentation.actualSurface != expectedSurface) {
            val surfaceName = when (expectedSurface) {
                ReadingSurface.TOOL_WINDOW -> "Tool Window"
                ReadingSurface.DOCUMENTATION_POPUP -> "Documentation popup"
                else -> expectedSurface.name
            }
            return ReadingOutcome.Rejected("wrong-surface", "Only the $surfaceName reports viewport progress")
        }
        val session = currentState.session
            ?: return ReadingOutcome.Rejected(ReadingOutcome.Rejected.NO_ACTIVE_BOOK, "Select a book before reading")
        val document = library.document(session.bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The active book is unavailable")
        val locator = document.normalize(requestedLocator)
            ?: return ReadingOutcome.Rejected("end-of-book", "The viewport is outside the readable content")
        val refreshed = currentState.presentations.mapValues { (existingWindowId, existing) ->
            if (existingWindowId == windowId) {
                existing
            } else {
                val slice = document.sliceFrom(locator, existing.actualSurface) ?: existing.slice
                existing.copy(slice = slice)
            }
        }
        if (saveImmediately) {
            library.saveProgress(session.bookId, locator)
        }
        currentState = currentState.copy(
            session = session.copy(locator = locator),
            presentations = refreshed,
            bookProgress = currentState.bookProgress + (session.bookId to document.progressAt(locator)),
        )
        progressPending = !saveImmediately
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun limitVisibleSlice(intent: ReadingIntent.LimitVisibleSlice): ReadingOutcome {
        val presentation = currentState.presentations[intent.windowId]
            ?: return ReadingOutcome.Rejected("not-visible", "Show the reader before limiting its visible slice")
        val slice = presentation.slice
        if (slice.startInclusive.spineItemId != slice.endExclusive.spineItemId) {
            return ReadingOutcome.Rejected("invalid-slice", "The visible slice crosses a chapter boundary")
        }
        val available = slice.plainText.codePointCount(0, slice.plainText.length)
        val visible = intent.visibleCodePoints.coerceIn(0, available)
        if (visible == available) return ReadingOutcome.StateChanged(currentState)
        val endChar = slice.plainText.offsetByCodePoints(0, visible)
        val limitedSlice = slice.copy(
            endExclusive = ReadingLocator(
                slice.startInclusive.spineItemId,
                slice.startInclusive.normalizedCodePointOffset + visible,
            ),
            plainText = slice.plainText.substring(0, endChar),
        )
        currentState = currentState.copy(
            presentations = currentState.presentations + (
                intent.windowId to presentation.copy(slice = limitedSlice)
                ),
        )
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun updateDynamicSlice(intent: ReadingIntent.UpdateDynamicSlice): ReadingOutcome {
        val presentation = currentState.presentations[intent.windowId]
            ?: return ReadingOutcome.Rejected("not-visible", "Show the reader before updating its page capacity")
        if (presentation.actualSurface != ReadingSurface.DISPERSED_COMMENTS) {
            return ReadingOutcome.Rejected("wrong-surface", "Only Dispersed Comments reports dynamic page capacity")
        }
        val session = currentState.session
            ?: return ReadingOutcome.Rejected(ReadingOutcome.Rejected.NO_ACTIVE_BOOK, "Select a book before reading")
        val document = library.document(session.bookId)
            ?: return ReadingOutcome.Rejected("book-not-found", "The active book is unavailable")
        val normalizedEnd = document.normalizeWithinChapter(intent.endExclusive)
            ?: return ReadingOutcome.Rejected("invalid-slice", "The measured page end is outside the chapter")
        if (normalizedEnd.precedes(presentation.slice.startInclusive)) {
            return ReadingOutcome.Rejected("invalid-slice", "The measured page end precedes the page start")
        }
        val updated = presentation.copy(slice = presentation.slice.copy(endExclusive = normalizedEnd))
        val normalizedPrevious = intent.previousPageStart?.let(document::normalizeWithinChapter)
        if (intent.previousPageStart != null && normalizedPrevious == null) {
            return ReadingOutcome.Rejected("invalid-slice", "The reconstructed previous page is outside the chapter")
        }
        if (normalizedPrevious != null && !normalizedPrevious.precedes(presentation.slice.startInclusive)) {
            return ReadingOutcome.Rejected("invalid-slice", "The reconstructed previous page does not precede this page")
        }
        dynamicPagination.getOrPut(intent.windowId, ::DynamicPaginationState)
            .recordReconstruction(normalizedPrevious)
        currentState = currentState.copy(
            presentations = currentState.presentations + (intent.windowId to updated),
        )
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun flushProgress(): ReadingOutcome {
        val session = currentState.session
        if (progressPending && session != null) {
            library.saveProgress(session.bookId, session.locator)
            progressPending = false
        }
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun refreshLibrary(): ReadingOutcome {
        flushProgress()
        val previousPresentations = currentState.presentations
        val refreshedState = reloadState(selectedSurface = currentState.selectedSurface)
        val session = refreshedState.session
        val document = session?.let { library.document(it.bookId) }
        val refreshedPresentations = if (session == null || document == null) {
            emptyMap()
        } else {
            previousPresentations.mapNotNull { (windowId, presentation) ->
                document.sliceFrom(session.locator, presentation.actualSurface)
                    ?.let { slice -> windowId to presentation.copy(slice = slice) }
            }.toMap()
        }
        currentState = refreshedState.copy(presentations = refreshedPresentations)
        return ReadingOutcome.StateChanged(currentState)
    }

    private fun deleteBook(bookId: BookId): ReadingOutcome {
        if (!library.deleteBook(bookId)) {
            return ReadingOutcome.Rejected("book-not-found", "The selected book is unavailable")
        }
        val removedCurrent = currentState.session?.bookId == bookId
        currentState = currentState.copy(
            books = library.books(),
            session = currentState.session.takeUnless { removedCurrent },
            tableOfContents = currentState.tableOfContents.takeUnless { removedCurrent }.orEmpty(),
            presentations = if (removedCurrent) emptyMap() else currentState.presentations,
            bookProgress = currentState.bookProgress - bookId,
        )
        return ReadingOutcome.StateChanged(currentState)
    }

    companion object {
        fun open(
            dataDirectory: Path,
            allowCreateWhenMissing: Boolean = true,
        ): ReadingApplication {
            val requested = dataDirectory.toAbsolutePath().normalize()
            val normalized = resolveMigratedLibrary(requested)
            return ReadingApplication(
                library = SqliteManagedLibrary.open(normalized),
                dataDirectory = normalized,
                directoryMigrator = ManagedLibraryDirectoryMigrator.default(),
                allowCreateWhenMissing = allowCreateWhenMissing && normalized == requested,
            )
        }
    }

    private fun reloadState(selectedSurface: ReadingSurface): ReadingApplicationState {
        return loadState(library, dataDirectory, selectedSurface)
    }

    private fun loadState(
        sourceLibrary: ManagedLibrary,
        sourceDirectory: Path,
        selectedSurface: ReadingSurface,
    ): ReadingApplicationState {
        val books = sourceLibrary.books()
        val currentBookId = sourceLibrary.currentBookId()
        val document = currentBookId?.let(sourceLibrary::document)
        val session = currentBookId?.let { bookId ->
            val locator = sourceLibrary.progress(bookId) ?: document?.startLocator()
            locator?.let { ReadingSession(bookId, it) }
        }
        return ReadingApplicationState(
            books = books,
            session = session,
            tableOfContents = document?.tableOfContents.orEmpty(),
            selectedSurface = selectedSurface,
            presentations = emptyMap(),
            dataDirectory = sourceDirectory,
            bookProgress = progressFor(sourceLibrary, books),
            libraryAvailable = true,
        )
    }

    private fun activateCandidateLibrary(
        candidate: ManagedLibrary,
        directory: Path,
        selectedSurface: ReadingSurface,
    ) {
        val normalized = directory.toAbsolutePath().normalize()
        try {
            check(Files.isRegularFile(normalized.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))) {
                "The managed library disappeared while it was being opened"
            }
            val loadedState = loadState(candidate, normalized, selectedSurface)
            check(Files.isRegularFile(normalized.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))) {
                "The managed library disappeared while it was being opened"
            }
            dataDirectory = normalized
            library = candidate
            allowCreateWhenMissing = false
            libraryAccessPaused = false
            pendingProgressWhileUnavailable = null
            progressPending = false
            currentState = loadedState
        } catch (failure: Throwable) {
            try {
                candidate.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private fun pauseAtCommittedLibrary(directory: Path, selectedSurface: ReadingSurface) {
        runCatching { library.close() }
        dataDirectory = directory.toAbsolutePath().normalize()
        library = SqliteManagedLibrary.open(dataDirectory)
        allowCreateWhenMissing = false
        libraryAccessPaused = true
        pendingProgressWhileUnavailable = null
        progressPending = false
        currentState = unavailableState(selectedSurface)
    }

    @Synchronized
    private fun ensureLibraryAvailable(): Boolean {
        val redirected = resolveMigratedLibrary(dataDirectory)
        if (redirected != dataDirectory) {
            capturePendingProgress()
            return resumeLibraryAt(redirected)
        }
        if (!allowCreateWhenMissing && !hasLibraryDatabase()) {
            capturePendingProgress()
            if (!libraryAccessPaused) pauseLibraryAccess()
            return false
        }
        if (!libraryAccessPaused) return true
        return resumeLibraryAt(dataDirectory)
    }

    private fun hasLibraryDatabase(): Boolean =
        Files.isRegularFile(dataDirectory.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))

    private fun pauseLibraryAccess() {
        val selectedSurface = currentState.selectedSurface
        capturePendingProgress()
        runCatching { library.close() }
        library = SqliteManagedLibrary.open(dataDirectory)
        libraryAccessPaused = true
        progressPending = false
        currentState = unavailableState(selectedSurface)
    }

    private fun capturePendingProgress() {
        if (progressPending) {
            currentState.session?.let { pendingProgressWhileUnavailable = it }
        }
    }

    private fun resumeLibraryAt(directory: Path): Boolean {
        val previousDirectory = dataDirectory
        val selectedSurface = currentState.selectedSurface
        var candidate: SqliteManagedLibrary? = null
        return runCatching {
            library.close()
            val normalized = directory.toAbsolutePath().normalize()
            check(Files.isRegularFile(normalized.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))) {
                "The managed library is still unavailable"
            }
            val opened = SqliteManagedLibrary.open(normalized)
            candidate = opened
            val pendingProgress = pendingProgressWhileUnavailable
            pendingProgress?.let { restorePendingProgressIfPossible(opened, it) }
            val loadedState = loadState(opened, normalized, selectedSurface)
            check(Files.isRegularFile(normalized.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME))) {
                "The managed library disappeared while it was being reopened"
            }
            library = opened
            candidate = null
            dataDirectory = normalized
            allowCreateWhenMissing = false
            pendingProgressWhileUnavailable = null
            progressPending = false
            currentState = loadedState
            libraryAccessPaused = false
            true
        }.getOrElse {
            runCatching { candidate?.close() }
            dataDirectory = previousDirectory
            library = SqliteManagedLibrary.open(previousDirectory)
            libraryAccessPaused = true
            false
        }
    }

    private fun restorePendingProgressIfPossible(sourceLibrary: ManagedLibrary, pending: ReadingSession) {
        val document = sourceLibrary.document(pending.bookId)
        val normalized = document?.normalize(pending.locator)
        if (normalized != null) {
            sourceLibrary.selectBook(pending.bookId)
            sourceLibrary.saveProgress(pending.bookId, normalized)
        }
    }

    private fun restoreSourceLibrary(source: Path) {
        val selectedSurface = currentState.selectedSurface
        runCatching { library.close() }
        dataDirectory = source
        library = SqliteManagedLibrary.open(source)
        if (!allowCreateWhenMissing && !hasLibraryDatabase()) {
            libraryAccessPaused = true
            currentState = unavailableState(selectedSurface)
        } else {
            currentState = runCatching {
                libraryAccessPaused = false
                reloadState(selectedSurface)
            }.getOrElse {
                libraryAccessPaused = true
                unavailableState(selectedSurface)
            }
        }
    }

    private fun unavailableState(selectedSurface: ReadingSurface): ReadingApplicationState = ReadingApplicationState(
        books = emptyList(),
        session = null,
        tableOfContents = emptyList(),
        selectedSurface = selectedSurface,
        presentations = emptyMap(),
        dataDirectory = dataDirectory,
        bookProgress = emptyMap(),
        libraryAvailable = false,
    )

    private fun libraryUnavailable(): ReadingOutcome.Rejected = ReadingOutcome.Rejected(
        "library-unavailable",
        "The configured library directory is unavailable; its path has been retained",
    )

    private fun progressFor(books: List<Book>): Map<BookId, Double> = progressFor(library, books)

    private fun progressFor(sourceLibrary: ManagedLibrary, books: List<Book>): Map<BookId, Double> {
        val stored = sourceLibrary.progressFractions()
        return books.associate { book -> book.id to (stored[book.id] ?: 0.0) }
    }
}

private fun BookDocument.startLocator(): ReadingLocator =
    ReadingLocator(spine.first().id, normalizedCodePointOffset = 0)

private enum class TargetDirectoryState {
    EMPTY_OR_MISSING,
    EXISTING_LIBRARY,
    UNAVAILABLE,
}

private fun inspectTargetDirectory(target: Path): TargetDirectoryState = runCatching {
    when {
        !Files.exists(target) -> TargetDirectoryState.EMPTY_OR_MISSING
        Files.isRegularFile(target.resolve(SQLITE_LIBRARY_DATABASE_FILE_NAME)) ->
            TargetDirectoryState.EXISTING_LIBRARY
        Files.isDirectory(target) && Files.list(target).use { entries -> !entries.findAny().isPresent } ->
            TargetDirectoryState.EMPTY_OR_MISSING
        else -> TargetDirectoryState.UNAVAILABLE
    }
}.getOrDefault(TargetDirectoryState.UNAVAILABLE)

private fun BookDocument.normalize(locator: ReadingLocator): ReadingLocator? {
    val index = spineIndex(locator.spineItemId)
    if (index < 0) return startLocator()
    val item = spine[index]
    val length = item.plainText.codePointCount(0, item.plainText.length).toLong()
    val normalized = normalizeWithinChapter(locator) ?: return startLocator()
    val maximumOrdinal = maximumContentOrdinalAt(normalized)
    if (
        normalized.normalizedCodePointOffset < length ||
        normalized.contentOrdinal < maximumOrdinal
    ) {
        return normalized
    }
    val next = spine.getOrNull(index + 1) ?: return null
    return ReadingLocator(next.id, normalizedCodePointOffset = 0)
}

private fun BookDocument.normalizeWithinChapter(locator: ReadingLocator): ReadingLocator? {
    val index = spineIndex(locator.spineItemId)
    if (index < 0) return null
    val length = spine[index].plainText.codePointCount(0, spine[index].plainText.length).toLong()
    if (locator.normalizedCodePointOffset !in 0..length) return null
    val maximumOrdinal = maximumContentOrdinalAt(locator)
    if (locator.contentOrdinal > maximumOrdinal) return null
    return locator.copy(locatorVersion = ReadingLocator.CURRENT_VERSION)
}

private fun BookDocument.maximumContentOrdinalAt(locator: ReadingLocator): Int =
    structuredContent(locator.spineItemId)
        .asSequence()
        .filterIsInstance<com.dlin.focusaide.domain.PublicationContent.Image>()
        .filter { it.startInclusive.normalizedCodePointOffset == locator.normalizedCodePointOffset }
        .maxOfOrNull { it.endExclusive.contentOrdinal }
        ?: 0

private fun BookDocument.sliceFrom(
    rawLocator: ReadingLocator,
    surface: ReadingSurface,
): ReadingSlice? {
    val locator = normalize(rawLocator) ?: return null
    val index = spineIndex(locator.spineItemId)
    if (index < 0) return null
    val item = spine[index]
    val totalCodePoints = item.plainText.codePointCount(0, item.plainText.length)
    val startCodePoint = locator.normalizedCodePointOffset.coerceAtMost(totalCodePoints.toLong()).toInt()
    if (surface.supportsStructuredContent) {
        val content = structuredContent(item.id)
        val startChar = item.plainText.offsetByCodePoints(0, startCodePoint)
        val chapterEnd = content.lastOrNull()?.endExclusive
            ?: ReadingLocator(item.id, totalCodePoints.toLong())
        val totalBookCodePoints = spine.sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
        val preceding = spine.take(index).sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
        val progress = if (totalBookCodePoints == 0L) {
            0.0
        } else {
            (preceding + startCodePoint).toDouble() / totalBookCodePoints
        }
        return ReadingSlice(
            startInclusive = locator,
            endExclusive = chapterEnd,
            plainText = item.plainText.substring(startChar),
            richHtml = null,
            spineTitle = item.title,
            wholeBookProgress = progress.coerceIn(0.0, 1.0),
            structuredContent = content,
        )
    }
    if (surface.supportsRichContent) {
        val totalBookCodePoints = spine.sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
        val preceding = spine.take(index).sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
        val progress = if (totalBookCodePoints == 0L) {
            0.0
        } else {
            (preceding + startCodePoint).toDouble() / totalBookCodePoints
        }
        return ReadingSlice(
            startInclusive = ReadingLocator(item.id, normalizedCodePointOffset = 0),
            endExclusive = ReadingLocator(item.id, normalizedCodePointOffset = totalCodePoints.toLong()),
            plainText = item.plainText,
            richHtml = richHtml(item.id),
            spineTitle = item.title,
            wholeBookProgress = progress.coerceIn(0.0, 1.0),
            initialViewportFraction = if (totalCodePoints == 0) {
                0.0
            } else {
                startCodePoint.toDouble() / totalCodePoints
            },
        )
    }
    val endCodePoint = chooseSliceEnd(item.plainText, startCodePoint, surface.targetCodePoints)
    val startChar = item.plainText.offsetByCodePoints(0, startCodePoint)
    val endChar = item.plainText.offsetByCodePoints(0, endCodePoint)
    val plain = item.plainText.substring(startChar, endChar)
    val end = ReadingLocator(item.id, endCodePoint.toLong())
    val totalBookCodePoints = spine.sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
    val preceding = spine.take(index).sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
    val progress = if (totalBookCodePoints == 0L) 0.0 else (preceding + startCodePoint).toDouble() / totalBookCodePoints
    return ReadingSlice(locator, end, plain, null, item.title, progress.coerceIn(0.0, 1.0))
}

private fun BookDocument.previousStart(
    locator: ReadingLocator,
    surface: ReadingSurface,
    targetCodePoints: Int = surface.targetCodePoints,
): ReadingLocator? {
    val index = spineIndex(locator.spineItemId)
    if (index < 0) return startLocator()
    if (surface.supportsRichContent) {
        if (locator.normalizedCodePointOffset > 0) return ReadingLocator(locator.spineItemId, 0)
        val previous = spine.getOrNull(index - 1) ?: return null
        val previousLength = previous.plainText.codePointCount(0, previous.plainText.length).toLong()
        return ReadingLocator(previous.id, (previousLength - 1).coerceAtLeast(0))
    }
    if (surface.supportsStructuredContent) {
        if (locator.normalizedCodePointOffset == 0L && locator.contentOrdinal == 0) {
            val previous = spine.getOrNull(index - 1) ?: return null
            val previousLength = previous.plainText.codePointCount(0, previous.plainText.length)
            return ReadingLocator(
                previous.id,
                previous.plainText.previousSliceStart(targetCodePoints, previousLength).toLong(),
            )
        }
        return ReadingLocator(
            locator.spineItemId,
            spine[index].plainText.previousSliceStart(
                targetCodePoints,
                locator.normalizedCodePointOffset.toInt(),
            ).toLong(),
        )
    }
    if (locator.normalizedCodePointOffset == 0L) {
        val previous = spine.getOrNull(index - 1) ?: return null
        return ReadingLocator(previous.id, previous.plainText.previousSliceStart(targetCodePoints).toLong())
    }
    return ReadingLocator(locator.spineItemId, spine[index].plainText.previousSliceStart(
        targetCodePoints,
        locator.normalizedCodePointOffset.toInt(),
    ).toLong())
}

private fun String.previousSliceStart(target: Int, before: Int = codePointCount(0, length)): Int {
    if (before <= 0) return 0
    var start = 0
    while (start < before) {
        val end = chooseSliceEnd(this, start, target)
        if (end >= before || end <= start) return start
        start = end
    }
    return 0
}

private fun BookDocument.progressAt(locator: ReadingLocator): Double {
    val index = spineIndex(locator.spineItemId)
    if (index < 0) return 0.0
    val total = spine.sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
    if (total == 0L) return 0.0
    val preceding = spine.take(index).sumOf { it.plainText.codePointCount(0, it.plainText.length).toLong() }
    val itemLength = spine[index].plainText.codePointCount(0, spine[index].plainText.length).toLong()
    val offset = locator.normalizedCodePointOffset.coerceIn(0, itemLength)
    return ((preceding + offset).toDouble() / total).coerceIn(0.0, 1.0)
}

private fun chooseSliceEnd(text: String, start: Int, target: Int): Int {
    val total = text.codePointCount(0, text.length)
    if (start >= total) return total
    val hardEnd = (start + target).coerceAtMost(total)
    if (hardEnd == total) return total
    val startChar = text.offsetByCodePoints(0, start)
    val hardEndChar = text.offsetByCodePoints(0, hardEnd)
    val candidate = text.substring(startChar, hardEndChar)
    val boundary = listOf(candidate.lastIndexOf("\n\n"), candidate.lastIndexOf(". "), candidate.lastIndexOf(' '))
        .maxOrNull()
        ?.takeIf { it >= target / 2 }
        ?: return hardEnd
    return start + candidate.substring(0, boundary + 1).codePointCount(0, boundary + 1)
}

private fun String.escapeHtml(): String = buildString(length) {
    this@escapeHtml.forEach { character ->
        append(
            when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                else -> character
            },
        )
    }
}
