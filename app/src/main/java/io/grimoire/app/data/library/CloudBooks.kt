package io.grimoire.app.data.library

import io.grimoire.app.data.book.BookFileStore
import io.grimoire.reading.sync.SyncIds
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.LibraryFavorites
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
import io.grimoire.app.data.sync.LockerMarks
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.ui.library.CloudBookState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** An import URL or the sync id of a source book. Two sources can use the same address. */
internal val NovelEntity.cloudKey: String
    get() = if (sourceId == LOCAL_SOURCE_ID) url else SyncIds.novelId(sourceId, url)

/**
 * The books in the library whose file is only in the Book Locker, so that they can be
 * told apart from the ones that open, and downloaded several at a time.
 */
@Singleton
class CloudBooks internal constructor(
    favorites: Flow<List<NovelEntity>?>,
    version: Flow<Long>,
    private val transfers: StateFlow<Map<String, BookTransfer>>,
    private val database: SyncSqlDatabase,
    /** By the address of an import, or the name a source book's row stores. */
    private val hasFile: (key: String) -> Boolean,
    /** Where the rest of the books go on when the page they were asked for on is left. */
    private val downloads: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val fetch: suspend (novelUrl: String) -> Boolean,
) {
    @Inject constructor(favorites: LibraryFavorites, books: BookLockerSync, database: AppDatabase, files: BookFileStore) : this(
        favorites.favorites, books.version, books.transfers, RoomSyncDatabase(database), { files.original(it) != null }, fetch = { books.download(it, isNoted = true) },
    )

    private data class Book(val source: Long, val url: String, val key: String)

    val states: Flow<Map<String, CloudBookState>> = combine(
        favorites.map { novels -> novels.orEmpty().map { Book(it.sourceId, it.url, it.cloudKey) } }.distinctUntilChanged(),
        version, transfers,
    ) { books, _, transfers -> books to transfers }
        .conflate()
        .map { (books, transfers) -> states(books, transfers) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    private suspend fun states(books: List<Book>, transfers: Map<String, BookTransfer>): Map<String, CloudBookState> {
        val stored = database.read { sql ->
            val ledger = sql.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='book_locker_files'") { true }.isNotEmpty()
            val receipts = if (ledger) " AND NOT EXISTS (SELECT 1 FROM book_locker_files k JOIN sync_state a " +
                "ON a.account=k.account WHERE k.novelId=s.id AND k.deletedThrough>=s.seq)" else ""
            sql.query(
                "SELECT s.id,s.fileSha256,f.storedAs FROM sync_novels s " +
                    "LEFT JOIN novels n ON n.sourceId=s.sourceId AND n.url=s.url " +
                    "LEFT JOIN novel_files f ON f.novelId=n.id WHERE s.fileSha256 IS NOT NULL AND s.inLibrary=1 " +
                    "AND (s.sourceId=${LocalBooks.SOURCE_ID} OR (n.favorite=1 AND s.fileFormat='epub')) $receipts",
            ) { it.text(0) to (it.text(1) to it.text(2)) }.toMap()
        }
        return buildMap {
            for (book in books) {
                if (transfers[book.key] == BookTransfer.Downloading) {
                    put(book.key, CloudBookState.DOWNLOADING)
                } else if (book.source == LOCAL_SOURCE_ID) {
                    val parsed = LocalBooks.parse(book.url) ?: continue
                    if (stored[parsed.novelId]?.first == parsed.sha256 && !hasFile(book.url)) put(book.key, CloudBookState.CLOUD_ONLY)
                } else {
                    val (_, local) = stored[book.key] ?: continue
                    if (local == null || !hasFile(local)) put(book.key, CloudBookState.CLOUD_ONLY)
                }
            }
        }
    }

    /**
     * Downloads the books at [urls], one after another. Null, or why the first of them that failed did. The tap is for
     * the books that are not here now: one that can be read by its turn, or that was deleted since, is left alone.
     */
    suspend fun download(urls: List<String>, visible: suspend (String) -> Boolean = { true }): BookFileProblem? = downloads.async {
        database.transaction { sql -> urls.forEach { LockerMarks.byHand(sql, LocalBooks.parse(it)?.novelId ?: it) } }
        fetchAll(urls, visible)
    }.await()

    private suspend fun isSettled(key: String): Boolean = hasFile(key) || database.transaction { sql ->
        val id = LocalBooks.parse(key)?.novelId ?: key
        LockerMarks.isDeletedHere(sql, id) || sql.query(
            "SELECT f.storedAs, EXISTS (SELECT 1 FROM chapters c JOIN chapter_content t ON t.chapterId=c.id WHERE c.novelId=n.id) " +
                "FROM sync_novels s JOIN novels n ON n.url=s.url AND " +
                "n.sourceId=CASE s.sourceId WHEN ${LocalBooks.SOURCE_ID} THEN $LOCAL_SOURCE_ID ELSE s.sourceId END " +
                "LEFT JOIN novel_files f ON f.novelId=n.id WHERE s.id=?", listOf(id),
        ) { it.long(1) == 1L || it.text(0)?.let(hasFile) == true }.any { it }
    }

    private suspend fun fetchAll(urls: List<String>, visible: suspend (String) -> Boolean): BookFileProblem? {
        var first: BookFileProblem? = null
        for (url in urls) {
            if (!visible(url) || isSettled(url)) continue
            // One on its way by itself is the person's from now on, and how it ends is for them. One they asked for before goes on.
            val moving = transfers.value[url] == BookTransfer.Downloading
            if (fetch(url) || moving && transfers.value[url] !is BookTransfer.Failed) continue
            // Without a reason nobody is signed in, and the Book Locker is out of reach.
            val problem = (transfers.value[url] as? BookTransfer.Failed)?.problem ?: BookFileProblem.FAILED
            if (problem.pause != null) return problem
            if (first == null) first = problem
            // The rest would only wait for the same.
            if (problem == BookFileProblem.FAILED || problem == BookFileProblem.UNAVAILABLE) break
        }
        return first
    }
}
