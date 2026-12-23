package io.grimoire.app.ui.screen.novelupdates

import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.novelupdates.NovelUpdatesEndpoints
import io.grimoire.app.data.novelupdates.NuListingFilter
import io.grimoire.app.data.novelupdates.NuRankingType
import io.grimoire.app.domain.novelupdates.NovelUpdatesInfoRepository
import io.grimoire.app.ui.screen.browse.loadErrorMessage
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/** The two NovelUpdates browse surfaces (Search has its own screen). */
enum class NuBrowseMode { RANKINGS, LATEST }

@HiltViewModel
class NovelUpdatesBrowserViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val repository: NovelUpdatesInfoRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val localizedContext = AppLocale.wrap(context)

    val pager = NuListingPager(viewModelScope, ::listingError) { page ->
        when (_mode.value) {
            NuBrowseMode.RANKINGS -> repository.ranking(_rankingType.value, _filter.value, page)
            NuBrowseMode.LATEST -> repository.latest(_filter.value, page)
        }
    }

    private val _mode = MutableStateFlow(
        savedStateHandle.get<String>("mode")
            ?.let { runCatching { NuBrowseMode.valueOf(it) }.getOrNull() }
            ?: NuBrowseMode.RANKINGS,
    )
    val mode: StateFlow<NuBrowseMode> = _mode.asStateFlow()

    private val _rankingType = MutableStateFlow(NuRankingType.POPULAR_ALL)
    val rankingType: StateFlow<NuRankingType> = _rankingType.asStateFlow()

    private val _filter = MutableStateFlow(NuListingFilter())
    val filter: StateFlow<NuListingFilter> = _filter.asStateFlow()

    init {
        pager.reload()
    }

    fun setRankingType(type: NuRankingType) {
        if (_rankingType.value == type) return
        _rankingType.value = type
        if (_mode.value == NuBrowseMode.RANKINGS) pager.reload()
    }

    /** Apply the shared Rankings/Latest filter form. */
    fun applyFilter(filter: NuListingFilter) {
        _filter.value = filter
        pager.reload()
    }

    /** The live NU page URL for the current mode/filter (for "Open website"). */
    fun currentPageUrl(): String = when (_mode.value) {
        NuBrowseMode.RANKINGS ->
            NovelUpdatesEndpoints.seriesRankingUrl(_rankingType.value, _filter.value, 1)
        NuBrowseMode.LATEST ->
            NovelUpdatesEndpoints.latestSeriesUrl(_filter.value, 1)
    }

    private fun listingError(error: Throwable): String {
        Log.w("NovelUpdatesBrowser", "Loading listing failed", error)
        return localizedContext.loadErrorMessage(error)
    }
}
