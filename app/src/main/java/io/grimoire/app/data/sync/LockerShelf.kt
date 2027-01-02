package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.reading.sync.BookFetchResult
import io.grimoire.reading.sync.BookFetchRule
import io.grimoire.reading.sync.BookFetchShelf
import io.grimoire.reading.sync.BookRest
import io.grimoire.reading.sync.FetchPause
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.WantedBook
import io.grimoire.reading.sync.decodeHlc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A book of which this device has neither a chapter's text nor the mark of a deletion, while the Book Locker has its
 * file and the library is complete enough to know where it belongs. Whether its [file] is here is for the caller to see.
 */
internal class MissingBook(
    val id: String, private val wireSource: Long, val url: String, val sha256: String, val size: Long,
    val recordedAt: Long, val seq: Long, val lastReadAt: Long, storedAs: String?,
) {
    private val isImport = wireSource == LocalBooks.SOURCE_ID

    /** As the `novels` table has it. */
    val sourceId get() = if (isImport) LOCAL_SOURCE_ID else wireSource

    /** What its transfer goes by. */
    val key = if (isImport) url else id

    /** What its file goes by, if it is here. */
    val file = if (isImport) url else storedAs

    companion object {
        /**
         * A later page of the pull can still bring the category of this book, and hide it. Until then nothing is
         * downloaded or said of it. After the last page a missing category is a deleted one, as in [LibraryMirror].
         */
        private const val CATEGORY_IS_COMING = "(s.categoryId IS NOT NULL AND EXISTS (SELECT 1 FROM sync_state WHERE scanDirty=1) AND NOT EXISTS " +
            "(SELECT 1 FROM sync_category_rows m JOIN categories c ON c.id=m.localId WHERE m.id=s.categoryId))"

        /** All of them, or the one with sync id [only]. The same question is asked again in the transaction that stores one. */
        fun find(sql: SyncSql, only: String? = null): List<MissingBook> {
            // Half a library says nothing of which book comes first, or of what was deleted elsewhere.
            if (!LockerMarks.isComplete(sql)) return emptyList()
            sql.execute(LOCKER_FILES)
            // What this device's clock is behind that of the service, whose times the account's records have.
            val behind = sql.query("SELECT serverTime-wallAtServerTime FROM sync_state") { it.long(0) }.singleOrNull() ?: 0L
            return sql.query(
                "SELECT s.id, s.sourceId, s.url, s.fileSha256, s.fileSize, s.hlc, s.seq, n.lastReadAt, f.storedAs, r.hlc " +
                    "FROM sync_novels s JOIN novels n ON n.url=s.url AND " +
                    "n.sourceId=CASE s.sourceId WHEN ${LocalBooks.SOURCE_ID} THEN $LOCAL_SOURCE_ID ELSE s.sourceId END " +
                    "LEFT JOIN novel_files f ON f.novelId=n.id LEFT JOIN sync_resumes r ON r.id=s.id " +
                    "WHERE n.favorite=1 AND s.inLibrary=1 AND s.fileSha256 IS NOT NULL " +
                    "AND (s.sourceId=${LocalBooks.SOURCE_ID} OR s.fileFormat='epub') AND NOT ${LockerMarks.isDeleted("s")} " +
                    "AND NOT EXISTS (SELECT 1 FROM chapters c JOIN chapter_content t ON t.chapterId=c.id WHERE c.novelId=n.id) " +
                    "AND NOT EXISTS (SELECT 1 FROM book_locker_files k JOIN sync_state a ON a.account=k.account " +
                    "WHERE k.novelId=s.id AND k.deletedThrough>=s.seq) AND NOT $CATEGORY_IS_COMING" + if (only == null) "" else " AND s.id=?",
                listOfNotNull(only),
            ) {
                // The resume of a book without chapters is not in the library yet.
                val elsewhere = it.text(9)?.let(::decodeHlc)?.wallMillis ?: 0
                val here = it.long(7)!!.let { at -> if (at > 0) at + behind else 0 }
                MissingBook(it.text(0)!!, it.long(1)!!, it.text(2)!!, it.text(3)!!, it.long(4) ?: 0, decodeHlc(it.text(5)!!).wallMillis,
                    it.long(6)!!, maxOf(here, elsewhere), it.text(8))
            }.filter { !it.isImport || LocalBooks.parse(it.url)?.sha256 == it.sha256 }
        }
    }
}

/** The library of this device, as the rule of automatic downloads sees it. What failed is kept in [LockerMarks]. */
internal class LockerShelf(
    private val database: SyncSqlDatabase,
    /** By the address of an import, or the name a source book's row stores. */
    private val original: (key: String) -> File?,
    private val transfers: () -> Map<String, BookTransfer>,
    /** See [BookLockerSync.fetchByItself]. */
    private val download: suspend (WantedBook) -> BookFetchResult,
    /** [BookLockerSync.fetchFailed]: after a reason was kept that the page of the book may show. */
    private val rested: () -> Unit,
    private val free: () -> Long,
    /** Whether there is a network now that automatic downloads may use. */
    private val hasNetwork: () -> Boolean,
    private val goesOn: suspend () -> Boolean,
    private val syncedAt: () -> Long,
    /** Whether the system stops a run now because it took too long. */
    private val isOutOfTime: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) : BookFetchShelf {
    override suspend fun books(): List<WantedBook> {
        val (missing, rests) = database.transaction { sql -> MissingBook.find(sql) to LockerMarks.rests(sql) }
        return missing.mapNotNull { book ->
            if (isMoving(book.key) || book.file?.let(original) != null) return@mapNotNull null
            WantedBook(book.id, book.sha256, book.size, book.lastReadAt, book.recordedAt, book.seq, rests[book.id to book.sha256])
        }
    }

    private fun isMoving(key: String) = transfers()[key].let { it == BookTransfer.Downloading || it == BookTransfer.Uploading }

    override fun syncedAt(): Long = syncedAt.invoke()

    override suspend fun freeBytes(): Long = free()

    override suspend fun mayGoOn(): Boolean = goesOn()

    override suspend fun fetch(book: WantedBook): BookFetchResult {
        val result = try {
            download(book)
        } catch (cancelled: CancellationException) {
            // Alone it would begin again at once, and end the same way. A network that went is no such end.
            if (isOutOfTime() && hasNetwork()) withContext(NonCancellable) {
                // Unless a person took it over, and it goes on.
                if (books().any { it.novelId == book.novelId }) rest(book, BookFetchRule.rest(book, BookRest.Reason.CUT_SHORT, now()))
            }
            throw cancelled
        }
        // Without a network nothing failed: the system starts the next run when one is back.
        val lost = result == BookFetchResult.Pauses(FetchPause.Reason.BUSY) && !hasNetwork()
        return if (lost) BookFetchResult.Stopped else result
    }

    override suspend fun rest(book: WantedBook, rest: BookRest) {
        database.transaction { LockerMarks.rest(it, book.novelId, book.sha256, rest) }
        rested()
    }

    override suspend fun pause(): FetchPause? = database.transaction { LockerMarks.pause(it) }

    /** An answer that comes after the account was left says nothing of the next one. */
    override suspend fun setPause(pause: FetchPause?) = database.transaction { if (LockerMarks.isComplete(it)) LockerMarks.setPause(it, pause) }

    /** Whether a book waits that may be spoken of: a hidden one only once the lock is [unlocked]. */
    suspend fun isAnyWaiting(unlocked: Boolean): Boolean {
        val waiting = books().filter { BookFetchRule.isDue(it, now(), syncedAt()) }
        if (waiting.isEmpty() || unlocked) return waiting.isNotEmpty()
        val open = database.read { sql ->
            sql.query(
                "SELECT n.sourceId, n.url FROM novels n LEFT JOIN categories c ON c.id=n.categoryId WHERE n.favorite=1 AND COALESCE(c.isHidden, 0)=0",
            ) { it.long(0)!! to it.text(1)!! }.mapTo(HashSet()) { (source, url) ->
                SyncIds.novelId(if (source == LOCAL_SOURCE_ID) LocalBooks.SOURCE_ID else source, url)
            }
        }
        return waiting.any { it.novelId in open }
    }
}
