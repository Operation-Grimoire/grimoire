package io.grimoire.app.ui.screen.novelupdates

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.novelupdates.NovelUpdatesEndpoints
import io.grimoire.app.data.novelupdates.NuBrowseFilter
import io.grimoire.app.data.novelupdates.NuTag
import io.grimoire.app.domain.novelupdates.NovelUpdatesInfoRepository
import io.grimoire.app.ui.screen.browse.loadErrorMessage
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NovelUpdatesSearchViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val repository: NovelUpdatesInfoRepository,
) : ViewModel() {

    private val localizedContext = AppLocale.wrap(context)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** The advanced filters, with the query as of the last search. */
    private val _filter = MutableStateFlow(NuBrowseFilter())
    val filter: StateFlow<NuBrowseFilter> = _filter.asStateFlow()

    val pager = NuListingPager(viewModelScope, ::listingError) { page ->
        repository.finder(_filter.value, page)
    }

    // The full NU tag vocabulary (loaded once from the Series Finder page).
    private val _tags = MutableStateFlow<List<NuTag>>(emptyList())
    val tags: StateFlow<List<NuTag>> = _tags.asStateFlow()

    private val _tagsLoading = MutableStateFlow(false)
    val tagsLoading: StateFlow<Boolean> = _tagsLoading.asStateFlow()

    init {
        pager.reload()
        loadTags()
    }

    /** Also asked for again when the filter form opens and an earlier try failed. */
    fun loadTags() {
        if (_tags.value.isNotEmpty() || _tagsLoading.value) return
        viewModelScope.launch {
            _tagsLoading.value = true
            _tags.value = runCatching { repository.tags() }.getOrDefault(emptyList())
            _tagsLoading.value = false
        }
    }

    fun setQuery(q: String) { _query.value = q }

    fun submitSearch() = applyFilter(_filter.value)

    /** Apply the advanced filter form together with the query as typed. */
    fun applyFilter(filter: NuBrowseFilter) {
        _filter.value = filter.copy(query = _query.value.takeIf { it.isNotBlank() })
        pager.reload()
    }

    /** The live Series Finder URL for the current query/filter. */
    fun currentPageUrl(): String = NovelUpdatesEndpoints.seriesFinderUrl(
        _filter.value.copy(query = _query.value.takeIf { it.isNotBlank() }),
        1,
    )

    private fun listingError(error: Throwable): String {
        Log.w("NovelUpdatesSearch", "Loading listing failed", error)
        return localizedContext.loadErrorMessage(error)
    }
}
