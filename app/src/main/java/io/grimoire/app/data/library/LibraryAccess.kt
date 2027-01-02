package io.grimoire.app.data.library

import androidx.room.withTransaction
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.classifyChapters
import io.grimoire.app.data.local.dao.CatalogBook
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import io.grimoire.reading.NovelKey
import io.grimoire.reading.storage.LibraryRepository
import io.grimoire.reading.sync.SyncSql

private class WaitingForCategory(val sourceId: Long, val url: String, val restoring: Boolean) : Exception()

/** Called inside the same transaction as the first write, including a whole backup or bulk Undo. */
internal fun SyncSql.hiddenOnReturn(sourceId: Long, url: String, restoring: Boolean = false): Long? {
    val category = LibraryMirror.returningCategory(this, sourceId, url, restoring)
    if (category.waiting) throw WaitingForCategory(sourceId, url, restoring)
    return category.hiddenId
}

/** Roll back before waiting so sync can finish. Check only the missing book between attempts. */
internal suspend fun <T> AppDatabase.withKnownCategories(block: suspend () -> T): T {
    while (true) {
        try {
            return block()
        } catch (pending: WaitingForCategory) {
            // Sync tables are outside Room's invalidation tracker.
            var retry = 250L
            do {
                delay(retry)
                retry = (retry * 2).coerceAtMost(5_000L)
            } while (withTransaction {
                LibraryMirror.returningCategory(
                    SupportSyncSql(openHelper.writableDatabase), pending.sourceId, pending.url, pending.restoring,
                ).waiting
            })
        }
    }
}

internal suspend fun <T> AppDatabase.withReturningBook(
    sourceId: Long, url: String, returning: Boolean = true, block: suspend (hiddenId: Long?) -> T,
): T = withKnownCategories {
    withTransaction {
        block(if (returning) SupportSyncSql(openHelper.writableDatabase).hiddenOnReturn(sourceId, url) else null)
    }
}

/** Re-read membership and shelves in the same Room transaction as a library action. */
class LibraryAccess internal constructor(
    private val db: AppDatabase,
    internal val unlocked: StateFlow<Boolean>,
) {
    @Inject constructor(db: AppDatabase, auth: HiddenCategoriesAuthManager) : this(db, auth.isUnlocked)

    fun catalogFavorites(sourceId: Long? = null) = combine(
        db.novelDao().catalogFavorites(sourceId), unlocked,
    ) { books, open -> if (open) books else books.filterNot { it.hidden } }

    /** Whether this book can be named, and whether it was here. While something is locked, neither is told of any book. */
    suspend fun isInTheOpen(id: Long): Boolean = db.withTransaction {
        db.novelDao().catalogBook(id)?.hidden == false && (unlocked.value || db.categoryDao().getAllOnce().none { it.isHidden })
    }

    internal suspend fun classifiedList(id: Long) = db.withTransaction {
        val book = db.novelDao().catalogBook(id) ?: return@withTransaction emptyList()
        if (book.locked(unlocked.value)) return@withTransaction emptyList()
        val rows = db.chapterDao().getChapterMetadataOnce(id)
        db.classifyChapters(book.novel, rows)
        rows
    }

    enum class AddResult { ADDED, LOCKED, UNCHANGED }

    /** A previous version can already have cached the book without its category. */
    private suspend fun restoredBook(sourceId: Long, url: String, hiddenId: Long?): CatalogBook? {
        val dao = db.novelDao()
        val book = dao.catalogBook(sourceId, url) ?: return null
        if (hiddenId == null || book.hidden) return book
        dao.updateCategory(book.novel.id, hiddenId)
        return CatalogBook(book.novel.copy(categoryId = hiddenId), hidden = true)
    }

    internal suspend fun cachedBook(sourceId: Long, url: String): CatalogBook? =
        db.withReturningBook(sourceId, url) { restoredBook(sourceId, url, it) }

    /** A hidden row already has an identity and a category. Add must never change either. */
    suspend fun add(key: NovelKey, library: LibraryRepository): AddResult =
        db.withReturningBook(key.sourceId, key.url) { hiddenId ->
            val book = restoredBook(key.sourceId, key.url, hiddenId) ?: return@withReturningBook AddResult.UNCHANGED
            when {
                book.locked(unlocked.value) -> AddResult.LOCKED
                book.novel.favorite -> AddResult.UNCHANGED
                library.setMembership(key, true) != null -> AddResult.ADDED
                else -> AddResult.UNCHANGED
            }
        }

    /** A late source response must not put back a category or overwrite a concurrent edit. */
    suspend fun cache(key: NovelKey, merge: (NovelEntity?) -> NovelEntity): CatalogBook =
        db.withReturningBook(key.sourceId, key.url) { hiddenId ->
            val previous = restoredBook(key.sourceId, key.url, hiddenId)
            if (previous?.locked(unlocked.value) == true) return@withReturningBook previous
            val merged = merge(previous?.novel)
            val next = if (previous == null && hiddenId != null) merged.copy(categoryId = hiddenId) else merged
            val id = db.novelDao().upsert(next)
            CatalogBook(next.copy(id = previous?.novel?.id ?: id), previous?.hidden == true || hiddenId != null)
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
        db.withKnownCategories {
            db.withTransaction {
                // Undo can return several books together between two pages of a pull.
                if (!favorite) {
                    val sql = SupportSyncSql(db.openHelper.writableDatabase)
                    val dao = db.novelDao()
                    for (chunk in ids.chunked(900)) for (row in dao.getByIds(chunk)) {
                        val hidden = sql.hiddenOnReturn(row.sourceId, row.url) ?: continue
                        restoredBook(row.sourceId, row.url, hidden)
                    }
                }
                if (visibleIds(ids, favorite) == ids) action()
            }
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

    /** Creates a visible category after the existing ones and moves the accessible books in [ids] into it. */
    suspend fun createCategoryAndMove(ids: Set<Long>, name: String): Long? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        return db.withTransaction {
            val visible = visibleIds(ids)
            if (visible.isEmpty()) return@withTransaction null
            val nextOrder = (db.categoryDao().getAllOnce().maxOfOrNull { it.order } ?: -1) + 1
            val newId = db.categoryDao().upsert(CategoryEntity(name = trimmed, order = nextOrder))
            for (id in visible) {
                db.novelDao().moveFavorite(id, newId, unlocked.value)
            }
            newId
        }
    }
}
