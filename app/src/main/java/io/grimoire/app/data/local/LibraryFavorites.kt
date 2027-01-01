package io.grimoire.app.data.local

import io.grimoire.app.data.local.dao.LibraryFavorite
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.NovelEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Favorites and category tabs have independent Room observers. Take visibility from
 * the same query as the books, even when the tab list still predates a new category.
 */
internal class FavoriteSnapshot(rows: List<LibraryFavorite>) {
    val all = rows.map { (book, hidden) ->
        if (hidden == null && book.categoryId != null) book.copy(categoryId = null) else book
    }
    private val visible = all.filterIndexed { index, _ -> rows[index].categoryHidden != true }

    fun books(unlocked: Boolean) = if (unlocked) all else visible
}

/** One Room observer shared by the library and cover preloader. Null until the first query. */
@Singleton
class LibraryFavorites @Inject constructor(
    novelDao: NovelDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val snapshot: StateFlow<FavoriteSnapshot?> = novelDao.libraryFavorites()
        .distinctUntilChanged()
        .map(::FavoriteSnapshot)
        .stateIn(scope, SharingStarted.Eagerly, null)

    val favorites: StateFlow<List<NovelEntity>?> = snapshot.map { it?.all }
        .stateIn(scope, SharingStarted.Eagerly, null)
}
