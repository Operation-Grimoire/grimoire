package io.grimoire.app.data.book

import android.util.Log
import androidx.room.withTransaction
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.storage.ObservedSavedChapter
import io.grimoire.reading.storage.SavedChapterDao
import io.grimoire.reading.storage.SavedChapterSnapshot
import io.grimoire.reading.sync.LocalBookFormat
import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gives an EPUB that is in the library already the text its file gives now, from the original that was
 * kept. Versions up to 1.0.6 left out some of it and stored some twice (docs/epub-text.md).
 *
 * Every chapter keeps its row and its address ([BookChapterWriter]), so its read mark, history and sync
 * identity stay. The synced progress is not touched: a new value would look like newer reading to other
 * devices.
 *
 * All of a book changes in one transaction, or nothing does: when its file cannot be read, the text
 * that was there stays. A book is tried [ATTEMPTS] times, also when the app was closed in the middle of
 * it, and is left as it is after that: it still opens, and a start must not end the same way each time.
 */
@Singleton
class BookTextUpdater @Inject constructor(
    private val database: AppDatabase,
    private val files: BookFileStore,
    private val writer: BookChapterWriter,
    private val images: ChapterImageStore,
) {
    private val running = files.changes
    private val failed = HashSet<String>()

    /**
     * Brings the book at [novelUrl] up to date, once. The reader waits for it before it reads a chapter,
     * so no open page ever has its text replaced.
     */
    suspend fun bringUpToDate(novelUrl: String) {
        if (LocalBooks.parse(novelUrl)?.format != LocalBookFormat.EPUB) return
        withContext(Dispatchers.IO) {
            if (files.hasCurrentText(novelUrl)) return@withContext
            running.withLock {
                val original = files.original(novelUrl) ?: return@withLock
                if (novelUrl in failed || files.hasCurrentText(novelUrl)) return@withLock
                val attempts = files.textAttempts(novelUrl)
                if (attempts >= ATTEMPTS) return@withLock
                try {
                    files.markTextAttempts(novelUrl, attempts + 1)
                    replace(novelUrl, EpubParser.parse(original, null))
                    files.markCurrentText(novelUrl)
                } catch (cancelled: CancellationException) {
                    runCatching { files.markTextAttempts(novelUrl, attempts) }
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(TAG, "The text of a book was not brought up to date", failure)
                    failed += novelUrl
                }
            }
        }
    }

    /** The same for every book in the library, one after the other. */
    suspend fun bringAllUpToDate() {
        database.novelDao().getKeyedEpubUrls().forEach { bringUpToDate(it) }
    }

    private suspend fun replace(novelUrl: String, parsed: ParsedBook) {
        var left = emptyList<String>()
        var book = 0L
        val replaced = database.withTransaction {
            val novel = database.novelDao().getBySourceUrl(LOCAL_SOURCE_ID, novelUrl) ?: return@withTransaction emptyList()
            val rows = database.chapterDao().getChaptersOnce(novel.id)
            // A book whose chapters came by sync only has nothing to replace.
            if (rows.none { database.chapterDao().getContentByteLength(it.id) != null }) return@withTransaction emptyList()
            val known = rowsOfBook(SupportSyncSql(database.openHelper.writableDatabase), novel, rows, parsed)
            book = novel.id
            left = known.left
            for (change in known.changes) {
                if (change.row != null && change.row.name != change.chapter.title) {
                    database.readingHistoryDao().rename(LOCAL_PKG, novelUrl, change.url, change.chapter.title)
                }
            }
            writer.write(novel, known.changes)
        }
        writer.clean(replaced)
        left.forEach { images.deleteChapter(book, it) }
    }

    private companion object {
        const val TAG = "BookTextUpdater"
        const val ATTEMPTS = 3
    }
}

/** Saved chapters, of an imported book only once its text is that of its file. */
class UpToDateSavedChapterDao(private val saved: SavedChapterDao, private val books: BookTextUpdater) : SavedChapterDao by saved {
    override suspend fun read(key: ChapterKey) = upToDate(key) { saved.read(key) }
    override suspend fun readSnapshot(key: ChapterKey): SavedChapterSnapshot? = upToDate(key) { saved.readSnapshot(key) }
    override suspend fun readObserved(key: ChapterKey): ObservedSavedChapter = upToDate(key) { saved.readObserved(key) }

    private suspend fun <T> upToDate(key: ChapterKey, read: suspend () -> T): T {
        if (key.novel.sourceId == LOCAL_SOURCE_ID) books.bringUpToDate(key.novel.url)
        return read()
    }
}
