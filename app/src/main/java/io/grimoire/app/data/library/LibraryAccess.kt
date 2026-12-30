package io.grimoire.app.data.library

import androidx.room.withTransaction
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import io.grimoire.reading.NovelKey
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.storage.LibraryRepository

/** Re-read membership and shelves in the same Room transaction as a library action. */
class LibraryAccess internal constructor(
    private val db: AppDatabase,
    private val unlocked: StateFlow<Boolean>,
) {
    @Inject constructor(db: AppDatabase, auth: HiddenCategoriesAuthManager) : this(db, auth.isUnlocked)

    fun catalogFavorites(sourceId: Long? = null) = combine(
        db.novelDao().catalogFavorites(sourceId), unlocked,
    ) { books, open -> if (open) books else books.filterNot { it.hidden } }

    internal data class SharedChapter(val sourceId: Long, val stored: StoredChapterContent?)

    /** A download can belong to a book outside the library. Check the book and row with the bytes. */
    internal suspend fun sharedChapter(chapter: ChapterEntity): SharedChapter? = db.withTransaction {
        val book = db.novelDao().catalogBook(chapter.novelId) ?: return@withTransaction null
        val chapters = db.chapterDao()
        if (book.locked(unlocked.value) || !chapters.isReadable(book.novel.id, chapter.id, chapter.url, requireBody = false)) {
            return@withTransaction null
        }
        SharedChapter(book.novel.sourceId, chapters.getContent(chapter.id))
    }

    enum class AddResult { ADDED, LOCKED, UNCHANGED }

    /** A hidden row already has an identity and a shelf. Add must never change either. */
    suspend fun add(key: NovelKey, library: LibraryRepository): AddResult = db.withTransaction {
        val book = db.novelDao().catalogBook(key.sourceId, key.url) ?: return@withTransaction AddResult.UNCHANGED
        when {
            book.locked(unlocked.value) -> AddResult.LOCKED
            book.novel.favorite -> AddResult.UNCHANGED
            library.setMembership(key, true) != null -> AddResult.ADDED
            else -> AddResult.UNCHANGED
        }
    }

    /** A late source response must not put back a shelf or overwrite a concurrent edit. */
    suspend fun cache(key: NovelKey, merge: (NovelEntity?) -> NovelEntity): CatalogBook = db.withTransaction {
        val dao = db.novelDao()
        val previous = dao.catalogBook(key.sourceId, key.url)
        if (previous?.locked(unlocked.value) == true) return@withTransaction previous
        val next = merge(previous?.novel)
        val id = dao.upsert(next)
        CatalogBook(next.copy(id = previous?.novel?.id ?: id), previous?.hidden == true)
    }

    private suspend fun shelves(ids: Set<Long>, favorite: Boolean?) = db.withTransaction {
        val rows = ids.chunked(900).flatMap { db.novelDao().getByIds(it) }
        val hidden = db.categoryDao().getAllOnce().filter { it.isHidden }.mapTo(hashSetOf()) { it.id }
        rows.filter { favorite == null || it.favorite == favorite }.associate { it.id to (it.categoryId in hidden) }
    }

    suspend fun visibleIds(ids: Set<Long>, favorite: Boolean = true): Set<Long> {
        val books = shelves(ids, favorite)
        return if (unlocked.value) books.keys else books.filterValues { !it }.keys
    }

    /** A confirmation concerns exactly the books that were shown. */
    suspend fun ifVisible(ids: Set<Long>, favorite: Boolean = true, action: suspend () -> Unit) {
        db.withTransaction {
            if (visibleIds(ids, favorite) == ids) action()
        }
    }

    // A migration leaves the old book outside the library. Its page still belongs
    // to the same shelf. Pending library actions also need current membership.
    fun watch(ids: Set<Long>, requireFavorite: Boolean = false) = combine(
        unlocked, db.invalidationTracker.createFlow("novels", "categories").map {
            shelves(ids, favorite = if (requireFavorite) true else null)
        },
    ) { open, books -> books.keys == ids && (open || books.values.none { it }) }

    // Linked pages follow their originating book, including the original of a migration.
    // A null id is still loading, zero is a public visit, and a failed lookup must close.
    // Websites start a fresh check for each visit, including a different blocked URL.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun watchPage(
        scope: CoroutineScope,
        book: StateFlow<Long?>,
        migrateFrom: Long = -1L,
        started: SharingStarted = SharingStarted.Eagerly,
        legacyWebsite: Boolean = false,
    ): StateFlow<Boolean?> =
        book.flatMapLatest { id ->
            if (id == null) return@flatMapLatest flowOf(null)
            val ids = setOf(id, migrateFrom).filterTo(mutableSetOf()) { it > 0L }
            when {
                // Old Update problems entries saved only a URL. Without the book
                // identity we can show it only in a library without hidden categories.
                id < 0L && legacyWebsite -> db.categoryDao().getAll().map { rows -> rows.none { it.isHidden } }
                id < 0L -> flowOf(false)
                ids.isEmpty() -> flowOf(true)
                else -> watch(ids)
            }
        }.stateIn(scope, started, if (book.value == 0L && migrateFrom <= 0L) true else null)

    suspend fun move(ids: Set<Long>, categoryId: Long?) {
        db.withTransaction {
            val destination = categoryId?.let { id ->
                db.categoryDao().getAllOnce().find { it.id == id } ?: return@withTransaction
            }
            for (id in visibleIds(ids)) {
                if (!unlocked.value && destination?.isHidden == true) return@withTransaction
                db.novelDao().moveFavorite(id, categoryId, unlocked.value)
            }
        }
    }
}
