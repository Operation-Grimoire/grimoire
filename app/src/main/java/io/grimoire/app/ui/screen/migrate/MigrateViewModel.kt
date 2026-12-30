package io.grimoire.app.ui.screen.migrate

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.ui.screen.browse.GlobalSearchResult
import io.grimoire.app.ui.screen.browse.loadErrorMessage
import io.grimoire.app.ui.screen.browse.searchSources
import io.grimoire.app.ui.screen.browse.searchTargets
import io.grimoire.app.ui.screen.browse.sortGlobalSearchResults
import io.grimoire.app.ui.screen.browse.withFinishedSource
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Drives the migration search screen: a global search, pre-seeded with the
 * source novel's title, used to find the same novel on another source. Picking
 * a result opens its detail screen, where the migration is confirmed.
 */
@HiltViewModel
class MigrateViewModel @Inject constructor(
    @ApplicationContext context: Context,
    savedStateHandle: SavedStateHandle,
    private val extensionManager: ExtensionManager,
    private val novelDao: NovelDao,
    access: io.grimoire.app.data.library.LibraryAccess,
) : ViewModel() {

    /** Resources in the in-app UI language, for error text surfaced to the screen. */
    private val localizedContext = AppLocale.wrap(context)

    private val sourceNovelId: Long = checkNotNull(savedStateHandle["novelId"])

    val visible = access.watch(setOf(sourceNovelId)).stateIn<Boolean?>(viewModelScope, SharingStarted.Eagerly, null)

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<GlobalSearchResult>>(emptyList())
    val searchResults: StateFlow<List<GlobalSearchResult>> = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    /** The query behind [searchResults]; null before the first search. */
    private val _submittedQuery = MutableStateFlow<String?>(null)
    val submittedQuery: StateFlow<String?> = _submittedQuery.asStateFlow()

    private var searchJob: Job? = null

    init {
        // Pre-seed the search with the novel's title and run it straight away.
        viewModelScope.launch {
            if (access.visibleIds(setOf(sourceNovelId)).isEmpty()) return@launch
            val novel = novelDao.getById(sourceNovelId) ?: return@launch
            _searchQuery.value = novel.title
            submitSearch()
        }
    }

    fun setQuery(q: String) {
        _searchQuery.value = q
    }

    /** Queries every installed catalogue source in parallel for [searchQuery]. */
    fun submitSearch() {
        val q = _searchQuery.value.trim()
        if (q.isBlank()) return
        searchJob?.cancel()
        val targets = searchTargets(extensionManager.extensions.value)
        _submittedQuery.value = q
        _searchResults.value = targets.map { it.pending() }
        _isSearching.value = true
        searchJob = viewModelScope.launch {
            searchSources(q, targets, localizedContext::loadErrorMessage) { finished ->
                _searchResults.update { withFinishedSource(it, finished) }
            }
            _searchResults.update { sortGlobalSearchResults(it, q) }
            _isSearching.value = false
        }
    }
}
