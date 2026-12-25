package io.grimoire.app.data.library

import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.LibraryFavorites
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.BookFileProblem
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.BookTransfer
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

/**
 * The imported books in the library whose file is only in the Book Locker, so that they can be
 * told apart from the ones that open, and downloaded several at a time.
 */
@Singleton
class CloudBooks internal constructor(
    favorites: Flow<List<NovelEntity>?>,
    version: Flow<Long>,
    private val transfers: StateFlow<Map<String, BookTransfer>>,
    private val database: SyncSqlDatabase,
    private val hasFile: (novelUrl: String) -> Boolean,
    /** Where the rest of the books go on when the page they were asked for on is left. */
    private val downloads: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val fetch: suspend (novelUrl: String) -> Boolean,
) {
    @Inject constructor(favorites: LibraryFavorites, books: BookLockerSync, database: AppDatabase, files: BookFileStore) : this(
        favorites.favorites, books.version, books.transfers, RoomSyncDatabase(database), { files.original(it) != null }, fetch = books::download,
    )

    /** The books that are not here, by novel URL. */
    val states: Flow<Map<String, CloudBookState>> = combine(
        favorites.map { novels -> novels.orEmpty().filter { it.sourceId == LOCAL_SOURCE_ID }.map { it.url } }.distinctUntilChanged(),
        version,
        transfers,
    ) { urls, _, transfers -> urls to transfers }
        .conflate()
        .map { (urls, transfers) -> states(urls, transfers) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    private suspend fun states(urls: List<String>, transfers: Map<String, BookTransfer>): Map<String, CloudBookState> {
        // The file is in place before its chapters are, so a book stays marked until both are here.
        val downloading = urls.filter { transfers[it] == BookTransfer.Downloading }
        val missing = urls.filterNot(hasFile).mapNotNull { url -> LocalBooks.parse(url)?.let { url to it } }
        if (missing.isEmpty()) return downloading.associateWith { CloudBookState.DOWNLOADING }
        val stored = database.transaction { sql ->
            sql.query("SELECT id, fileSha256 FROM sync_novels WHERE fileSha256 IS NOT NULL") { it.text(0) to it.text(1) }
        }.toMap()
        return missing.filter { (_, key) -> stored[key.novelId] == key.sha256 }
            .associate { (url, _) -> url to CloudBookState.CLOUD_ONLY } + downloading.associateWith { CloudBookState.DOWNLOADING }
    }

    /** Downloads the books at [urls], one after another. Null, or why the first of them that failed did. */
    suspend fun download(urls: List<String>): BookFileProblem? = downloads.async { fetchAll(urls) }.await()

    private suspend fun fetchAll(urls: List<String>): BookFileProblem? {
        var first: BookFileProblem? = null
        for (url in urls) {
            if (transfers.value[url] == BookTransfer.Downloading || fetch(url)) continue
            // Without a reason nobody is signed in, and the Book Locker is out of reach.
            val problem = (transfers.value[url] as? BookTransfer.Failed)?.problem ?: BookFileProblem.FAILED
            if (first == null) first = problem
            // The rest would only wait for the same.
            if (problem == BookFileProblem.FAILED || problem == BookFileProblem.UNAVAILABLE) break
        }
        return first
    }
}
