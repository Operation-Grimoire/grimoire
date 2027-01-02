package io.grimoire.app.data.book

import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.StringRes
import io.grimoire.app.R
import java.io.IOException
import java.util.zip.ZipException

/** Why a book was not added, in words for the reader. The technical cause goes to the log. */
enum class BookImportFailure(@StringRes val message: Int) {
    INVALID_EPUB(R.string.book_import_invalid_epub),
    NO_TEXT(R.string.book_import_no_text),
    UNSUPPORTED_FILE(R.string.book_import_unsupported),
    CANT_OPEN(R.string.book_import_cant_open),
    ADD_FAILED(R.string.book_import_add_failed),
    MISSING_ORIGINAL(R.string.source_book_missing),
    DIFFERENT_ORIGINAL(R.string.book_locker_error_damaged),
    NO_SPACE(R.string.source_book_no_space),
    RESTORE_FAILED(R.string.load_error_generic),
}

/** A file that is not a book the app can read. [detail] is for the log only. */
class UnreadableBookException(val failure: BookImportFailure, detail: String) : IllegalArgumentException(detail)

/** What [BookImporter] fails with. Its [message] is the sentence of [failure] in the app's language. */
class BookImportException(val failure: BookImportFailure, message: String, cause: Throwable) : Exception(message, cause)

/** A book that was to come by itself may not come any more. Nothing of it was kept, and it is no failure. */
internal class BookNotWantedException : Exception()

/** [fallback] is what an unexpected failure means at the step it came from. */
internal fun bookImportFailure(cause: Throwable, fallback: BookImportFailure): BookImportFailure = when (cause) {
    is BookImportException -> cause.failure
    is UnreadableBookException -> cause.failure
    is ZipException -> BookImportFailure.INVALID_EPUB
    else -> fallback
}

/** Use the same failure boundary as importing, including failures from the parser. */
internal inline fun repairing(
    log: (Throwable) -> Unit = {},
    block: () -> BookImportFailure?,
): BookImportFailure? = try {
    block()
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    log(failure)
    repairFailure(failure)
}

/** A full device can fail either a database transaction or a file write. */
internal fun repairFailure(cause: Throwable): BookImportFailure {
    val full = generateSequence(cause) { it.cause }.take(32).any {
        it is SQLiteFullException || it is ErrnoException && it.errno == OsConstants.ENOSPC ||
            it is IOException && it.message?.contains("ENOSPC") == true
    }
    if (full) return BookImportFailure.NO_SPACE
    return bookImportFailure(cause, BookImportFailure.RESTORE_FAILED)
}
