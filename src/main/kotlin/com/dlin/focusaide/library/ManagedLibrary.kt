package com.dlin.focusaide.library

import com.dlin.focusaide.domain.Book
import com.dlin.focusaide.domain.BookDocument
import com.dlin.focusaide.domain.BookId
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import java.nio.file.Path

interface ManagedLibrary : AutoCloseable {
    fun importBook(
        source: Path,
        cancellationProbe: CancellationProbe = CancellationProbe.NONE,
        textEncodingOverride: String? = null,
    ): ImportResult
    fun books(): List<Book>
    fun document(bookId: BookId): BookDocument?
    fun currentBookId(): BookId?
    fun selectBook(bookId: BookId)
    fun progress(bookId: BookId): ReadingLocator?
    fun progressFractions(): Map<BookId, Double>
    fun saveProgress(bookId: BookId, locator: ReadingLocator)
    fun deleteBook(bookId: BookId): Boolean
}
