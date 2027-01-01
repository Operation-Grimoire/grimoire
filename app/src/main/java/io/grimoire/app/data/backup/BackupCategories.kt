package io.grimoire.app.data.backup

import io.grimoire.app.data.library.hiddenOnReturn
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.reading.sync.SyncSql

/** References have meaning only inside this file. Older files only have names. */
internal class RestoredCategories(
    categories: List<Pair<BackupCategory, CategoryEntity>>,
    private val hiddenHere: Set<Long>,
) {
    private val byName = categories.groupBy { it.first.name }
    private val byRef = categories.groupBy { it.first.ref }

    fun target(book: BackupNovel, current: Long?, sql: SyncSql? = null): Long? {
        val named = byName[book.categoryName].orEmpty()
        val exact = book.categoryRef?.let { byRef[it]?.singleOrNull() }?.second
        val target = exact ?: named.firstOrNull { it.second.isHidden }?.second ?: named.firstOrNull()?.second
        if (target?.isHidden == true) return target.id
        if (current in hiddenHere) return current
        return sql?.hiddenOnReturn(book.sourceId, book.url, restoring = true)
            ?: target?.takeUnless { it.isDefault }?.id
    }
}

internal suspend fun CategoryDao.restoreCategories(saved: List<BackupCategory>): RestoredCategories {
    val local = getAllOnce()
    var default = local.firstOrNull { it.isDefault }
    val available = local.filterNot { it.isDefault }.groupBy { it.name to it.isHidden }
        .mapValues { ArrayDeque(it.value) }
    val categories = saved.map { category ->
        // A hidden default could not be reached or unhidden. Give it a separate shelf.
        val isDefault = category.isDefault && !category.isHidden
        val match = if (isDefault) default else available[category.name to category.isHidden]?.removeFirstOrNull()
        val row = CategoryEntity(name = category.name, order = category.order, isDefault = isDefault,
            isHidden = category.isHidden)
        val stored = when {
            match == null -> row.copy(id = upsert(row))
            isDefault -> row.copy(id = match.id).also { upsert(it) }
            else -> match
        }
        if (isDefault) default = stored
        category to stored
    }
    // Two old source IDs can resolve to one book. A second entry cannot undo
    // a hidden category created earlier in this same restore.
    val hidden = local.filter { it.isHidden }.mapTo(mutableSetOf()) { it.id }
    categories.filter { it.second.isHidden }.mapTo(hidden) { it.second.id }
    return RestoredCategories(categories, hidden)
}
