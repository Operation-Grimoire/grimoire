package io.grimoire.app.data.book

import android.util.Log
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.IOException
import java.util.zip.ZipException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gives the chapters of EPUBs from a source, which earlier versions only numbered, their lasting addresses
 * (docs/epub-chapters.md), once for each book: soon after the app started, or when the book is opened before that. A file
 * that comes later brings them itself ([BookImporter]).
 *
 * A book that cannot move keeps working by its numbers. It is tried [ATTEMPTS] times, also when the app was closed in
 * the middle of it. A full device or a stop is no attempt.
 */
@Singleton
class SourceBookMover internal constructor(
    private val books: suspend () -> List<Long>, private val file: suspend (Long) -> String?, private val move: suspend (Long) -> Boolean,
    private val files: BookFileStore, private val numbers: suspend (Long) -> String?,
    /** Whether a reader or read-aloud has the chapters of the book by their addresses. The number is that of the readers that ask. */
    private val isInUse: suspend (Long, Int) -> Boolean,
) {
    @Inject constructor(
        database: AppDatabase, importer: BookImporter, files: BookFileStore, reader: ActiveReaderTracker, tts: dagger.Lazy<TtsPlaybackManager>,
    ) : this(
        books = { database.sourceChapterDao().numberedBooks() },
        file = { database.novelDao().original(it)?.storedAs },
        move = importer::moveSource,
        files = files,
        numbers = { database.sourceChapterDao().numbers(it) },
        isInUse = { id, asking -> tts.get().usesBook(id) || database.novelDao().getById(id)?.let { reader.readersOf(it.url) > asking } == true },
    )

    private val failed = HashSet<String>()

    /** All books, one after the other. One that is open waits for the next start. */
    suspend fun moveAll() = withContext(Dispatchers.IO) { books().forEach { move(it, readers = 0) } }

    /** For the reader that is about to open the book, before it has any address of a chapter. */
    suspend fun moveForReader(novelId: Long) = withContext(Dispatchers.IO) { if (novelId in books()) move(novelId, readers = 1) }

    /** For read-aloud, once it says that it uses the book: no move starts then, and one that runs is over after this. */
    suspend fun awaitMove(novelId: Long) = withContext(Dispatchers.IO) { if (novelId in books()) files.changes.withLock {} }

    /**
     * Where the chapter is that a screen kept from an earlier version knows by its number, as at [url] of the book at
     * [novelUrl]. Null for any other address, and when two editions had different chapters at that number.
     */
    suspend fun addressNow(novelId: Long, novelUrl: String, url: String): String? =
        sourceChapterPlace(novelUrl, url)?.let { n -> numbers(novelId)?.let(EpubNumbers::decode)?.chapterAt(n, title = null, NumberingApp.PHONE) }

    private suspend fun move(novelId: Long, readers: Int) = files.changes.withLock {
        val key = file(novelId) ?: return@withLock
        if (key in failed || files.original(key) == null || isInUse(novelId, readers)) return@withLock
        val attempts = files.textAttempts(key)
        if (attempts >= ATTEMPTS) return@withLock
        fun count(attempts: Int) = runCatching { files.markTextAttempts(key, attempts) }
        try {
            count(attempts + 1)
            if (move(novelId)) files.forgetTextAttempts(key) else count(attempts)
        } catch (cancelled: CancellationException) {
            count(attempts)
            throw cancelled
        } catch (failure: Throwable) {
            Log.w(TAG, "The chapters of a source book were not moved", failure)
            // Only what the file itself is the reason of fails the same way each time.
            val passing = repairFailure(failure) == BookImportFailure.NO_SPACE ||
                failure is IOException && failure !is ZipException && failure !is EOFException
            if (passing) count(attempts)
            failed += key
        }
    }

    private companion object {
        const val TAG = "SourceBookMover"
        const val ATTEMPTS = 3
    }
}
