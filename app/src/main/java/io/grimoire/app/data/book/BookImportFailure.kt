package io.grimoire.app.data.book

import androidx.annotation.StringRes
import io.grimoire.app.R
import java.util.zip.ZipException

/** Why a book was not added, in words for the reader. The technical cause goes to the log. */
enum class BookImportFailure(@StringRes val message: Int) {
    INVALID_EPUB(R.string.book_import_invalid_epub),
    NO_TEXT(R.string.book_import_no_text),
    UNSUPPORTED_FILE(R.string.book_import_unsupported),
    CANT_OPEN(R.string.book_import_cant_open),
    ADD_FAILED(R.string.book_import_add_failed),
}

/** A file that is not a book the app can read. [detail] is for the log only. */
class UnreadableBookException(val failure: BookImportFailure, detail: String) : IllegalArgumentException(detail)

/** What [BookImporter] fails with. Its [message] is the sentence of [failure] in the app's language. */
class BookImportException(val failure: BookImportFailure, message: String, cause: Throwable) : Exception(message, cause)

/** [fallback] is what an unexpected failure means at the step it came from. */
internal fun bookImportFailure(cause: Throwable, fallback: BookImportFailure): BookImportFailure = when (cause) {
    is BookImportException -> cause.failure
    is UnreadableBookException -> cause.failure
    is ZipException -> BookImportFailure.INVALID_EPUB
    else -> fallback
}
