package io.grimoire.app.ui.screen.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A deleted category and the novels that were in it, kept until its Undo notice goes away. */
internal data class DeletedCategory(val category: CategoryEntity, val novelIds: List<Long>) {
    fun visibleWhen(unlocked: Boolean) = unlocked || !category.isHidden
}

/**
 * The categories whose order changes when one of the [listed] ids moves [from] one index [to]
 * another. Those of [all] that are not listed keep their place among the rest.
 */
internal fun reorderCategories(all: List<CategoryEntity>, listed: List<Long>, from: Int, to: Int): List<CategoryEntity> {
    if (from == to || from !in listed.indices || to !in listed.indices) return emptyList()
    val byId = all.associateBy { it.id }
    val moved = listed.toMutableList().apply { add(to, removeAt(from)) }.mapNotNull(byId::get)
    val movedIds = moved.mapTo(mutableSetOf()) { it.id }
    val next = moved.iterator()
    return all.map { if (it.id in movedIds) next.next() else it }
        .mapIndexedNotNull { index, category -> category.copy(order = index).takeIf { it != category } }
}

internal enum class VisibilityAction { SET_PIN, UNLOCK, TOGGLE }

internal fun visibilityAction(category: CategoryEntity, hasPin: Boolean, unlocked: Boolean): VisibilityAction? = when {
    category.isDefault || (category.isHidden && !unlocked) -> null
    !hasPin -> VisibilityAction.SET_PIN
    !unlocked -> VisibilityAction.UNLOCK
    else -> VisibilityAction.TOGGLE
}

@HiltViewModel
class ManageCategoriesViewModel @Inject constructor(
    private val categoryDao: CategoryDao,
    private val novelDao: NovelDao,
    private val authManager: HiddenCategoriesAuthManager,
) : ViewModel() {

    val isUnlocked: StateFlow<Boolean> = authManager.isUnlocked

    val hasPin: StateFlow<Boolean> = authManager.hasPin
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val biometricEnabled: StateFlow<Boolean> = authManager.biometricEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val allCategories: StateFlow<List<CategoryEntity>?> = categoryDao.getAll()
        .stateIn<List<CategoryEntity>?>(viewModelScope, SharingStarted.Eagerly, null)

    /** Null until they have been read. Hidden categories stay out of the list until they are unlocked. */
    val categories: StateFlow<List<CategoryEntity>?> =
        combine(allCategories, authManager.isUnlocked) { all, unlocked ->
            if (unlocked) all else all?.filter { !it.isHidden }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** True when unlocking would reveal something: a PIN is set and a category is hidden. */
    val canUnlockHidden: StateFlow<Boolean> = combine(
        authManager.isUnlocked,
        authManager.hasPin,
        allCategories,
    ) { unlocked, hasPin, all -> !unlocked && hasPin && all.orEmpty().any { it.isHidden } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _deleted = MutableStateFlow<DeletedCategory?>(null)
    internal val deleted: StateFlow<DeletedCategory?> = _deleted.asStateFlow()

    init {
        viewModelScope.launch {
            isUnlocked.collect { unlocked ->
                _deleted.value?.takeUnless { it.visibleWhen(unlocked) }?.let(::deletedNoticeShown)
            }
        }
    }

    fun add(name: String) = viewModelScope.launch {
        // Order from the unfiltered table, not `categories`: that flow excludes
        // hidden categories while locked, so its size collides with their orders.
        val nextOrder = (categoryDao.getAllOnce().maxOfOrNull { it.order } ?: -1) + 1
        categoryDao.upsert(CategoryEntity(name = name.trim(), order = nextOrder))
    }

    fun rename(category: CategoryEntity, name: String) = viewModelScope.launch {
        if (category.isHidden && !isUnlocked.value) return@launch
        categoryDao.upsert(category.copy(name = name.trim()))
    }

    fun setHidden(id: Long, hidden: Boolean) = viewModelScope.launch {
        if (hasPin.value && isUnlocked.value) categoryDao.setHidden(id, hidden)
    }

    /** Moves the category's novels back to the default one. Offers Undo when there were any. */
    fun delete(category: CategoryEntity) = viewModelScope.launch {
        val novelIds = novelDao.getAll().filter { it.categoryId == category.id }.map { it.id }
        if (category.isHidden && !isUnlocked.value) return@launch
        novelDao.clearCategory(category.id)
        categoryDao.delete(category)
        _deleted.value = DeletedCategory(category, novelIds).takeIf { novelIds.isNotEmpty() && it.visibleWhen(isUnlocked.value) }
    }

    internal fun undoDelete(deleted: DeletedCategory) = viewModelScope.launch {
        if (!deleted.visibleWhen(isUnlocked.value)) return@launch
        // Same id, so the novels and a remembered library tab find it again.
        categoryDao.upsert(deleted.category)
        deleted.novelIds.forEach { id ->
            // Leave alone a novel the user has moved somewhere else since.
            if (novelDao.getById(id)?.categoryId == null) {
                novelDao.updateCategory(id, deleted.category.id)
            }
        }
    }

    internal fun deletedNoticeShown(deleted: DeletedCategory) {
        _deleted.compareAndSet(deleted, null)
    }

    fun move(fromIndex: Int, toIndex: Int) = viewModelScope.launch {
        // The listed categories leave out hidden ones while locked, so the full table is renumbered.
        val listed = categories.value.orEmpty().map { it.id }
        reorderCategories(categoryDao.getAllOnce(), listed, fromIndex, toIndex).forEach { categoryDao.upsert(it) }
    }

    suspend fun verifyAndUnlock(pin: String): Boolean {
        val ok = authManager.verifyPin(pin)
        if (ok) authManager.unlock()
        return ok
    }

    fun unlockFromBiometric() = authManager.unlock()
}
