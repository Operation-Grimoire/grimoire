package io.grimoire.app.data.library

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.reading.sync.LocalBooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** What has to be answered before [ids] leave the library. */
data class RemovalQuestion(
    val ids: Set<Long>,
    /** The book's title when it is only one. */
    val title: String?,
    /** How many of [ids] are imported books. */
    val imported: Int,
    /** The account takes them out of the library on every device. */
    val everywhere: Boolean,
    /** The Book Locker holds a file of theirs, and keeps it. */
    val fileStays: Boolean,
)

/** Novels that just left the library, for the message that says so. */
data class RemovedNovels(val ids: Set<Long>, val canUndo: Boolean, val at: Long)

/**
 * Takes novels out of the library, wherever that is asked for.
 *
 * A novel can be found again at its source, so it goes at once and can be put back. An imported
 * book cannot, so one among them is enough to ask first. The desktop app has the same rule.
 *
 * Leaving the library changes only that. Category, rating, settings, chapters and the original
 * file stay on the device, so putting a novel back restores them, also after a sync has sent the
 * removal: the account then hears that the novel is in the library again.
 */
@Singleton
class LibraryRemoval internal constructor(
    private val novelDao: NovelDao,
    private val signedIn: () -> Boolean,
    private val inBookLocker: suspend (novelUrl: String) -> Boolean,
    private val now: () -> Long,
) {
    @Inject constructor(novelDao: NovelDao, sync: SyncRunner, books: BookLockerSync) : this(
        novelDao, { sync.connection != null }, { books.view(it)?.inCloud == true }, System::currentTimeMillis,
    )

    private val _removed = MutableStateFlow<RemovedNovels?>(null)

    /** The last removal until its message was shown. It outlives the screen it was asked on. */
    val removed: StateFlow<RemovedNovels?> = _removed.asStateFlow()

    /** Null when [ids] can go without a question. */
    suspend fun question(ids: Set<Long>): RemovalQuestion? = withContext(Dispatchers.IO) {
        val novels = ids.chunked(QUERY_LIMIT).flatMap { novelDao.getByIds(it) }
        val imported = novels.filter { it.sourceId == LOCAL_SOURCE_ID }
        if (imported.isEmpty()) return@withContext null
        val account = signedIn()
        RemovalQuestion(
            ids = ids,
            title = novels.singleOrNull()?.effectiveTitle,
            imported = imported.size,
            // A book from before books were keyed by their file is on this device only.
            everywhere = account && novels.any { it.sourceId != LOCAL_SOURCE_ID || LocalBooks.parse(it.url) != null },
            fileStays = account && imported.any { inBookLocker(it.url) },
        )
    }

    suspend fun remove(ids: Set<Long>, canUndo: Boolean) = withContext(NonCancellable) {
        val at = now()
        ids.chunked(QUERY_LIMIT).forEach { novelDao.leaveLibrary(it, at) }
        _removed.value = RemovedNovels(ids, canUndo, at)
    }

    suspend fun undo(novels: RemovedNovels) = withContext(NonCancellable) {
        novels.ids.chunked(QUERY_LIMIT).forEach { novelDao.returnToLibrary(it) }
    }

    /** Whether the message is still worth showing: it is not long ago, and none of them was added again since. */
    suspend fun isCurrent(novels: RemovedNovels): Boolean = now() - novels.at in 0..MESSAGE_LIFE_MS &&
        novels.ids.chunked(QUERY_LIMIT).none { ids -> novelDao.getByIds(ids).any { it.favorite } }

    fun messageShown(novels: RemovedNovels) {
        _removed.compareAndSet(novels, null)
    }

    private companion object {
        /** SQLite takes 999 arguments. */
        const val QUERY_LIMIT = 900

        /** A message somebody walked away from is not shown on a page opened much later. */
        const val MESSAGE_LIFE_MS = 10_000L
    }
}
