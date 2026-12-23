package io.grimoire.app.ui.screen.novelupdates

import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.local.dao.NuBookmarkDao
import io.grimoire.app.data.local.entity.NuBookmarkEntity
import io.grimoire.app.data.novelupdates.NovelUpdatesEndpoints
import io.grimoire.app.data.novelupdates.NuSeries
import io.grimoire.app.domain.novelupdates.NovelUpdatesInfoRepository
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.ui.screen.browse.loadErrorMessage
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

private const val TAG = "NuSeriesViewModel"

sealed interface NuSeriesState {
    data object Loading : NuSeriesState
    data class Loaded(val series: NuSeries) : NuSeriesState
    data class Error(val message: String) : NuSeriesState
}

@HiltViewModel
class NovelUpdatesSeriesViewModel @Inject constructor(
    @ApplicationContext context: Context,
    savedStateHandle: SavedStateHandle,
    private val repository: NovelUpdatesInfoRepository,
    private val extensionRepository: ExtensionRepository,
    private val extensionManager: ExtensionManager,
    private val coordinator: ExtensionInstallCoordinator,
    private val bookmarkDao: NuBookmarkDao,
) : ViewModel() {

    private val localizedContext = AppLocale.wrap(context)

    private val slug: String = checkNotNull(savedStateHandle["slug"])

    val isBookmarked: StateFlow<Boolean> = bookmarkDao.isBookmarked(slug)
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _state = MutableStateFlow<NuSeriesState>(NuSeriesState.Loading)
    val state: StateFlow<NuSeriesState> = _state.asStateFlow()

    /**
     * Installed/available extensions whose declared NovelUpdates groups match
     * one of this series' release groups or English publishers, so the screen
     * can offer to open (or install) the source the series is translated by.
     */
    private val _sourceLinks = MutableStateFlow<List<ExtensionItem>>(emptyList())
    val sourceLinks: StateFlow<List<ExtensionItem>> = _sourceLinks.asStateFlow()

    /** Per-package install progress/errors, keyed by package name. */
    val installStates: StateFlow<Map<String, InstallState>> = coordinator.installStates

    /** Head of the coordinator-backed FIFO queue of APKs awaiting the Android installer in SYSTEM mode. */
    val pendingSystemInstall: StateFlow<File?> = coordinator.pendingSystemInstall

    val pendingTofu: StateFlow<TofuConfirmationRequest?> = coordinator.pendingTofu

    init {
        load()
        // Re-resolve source links whenever installed extensions change so a
        // 1-tap private install flips from "Install" to "Open" immediately.
        viewModelScope.launch {
            extensionManager.extensions.drop(1).collect {
                (state.value as? NuSeriesState.Loaded)?.let { loaded ->
                    refreshSourceLinks(loaded.series)
                }
            }
        }
    }

    fun retry() = load()

    /** Save or remove this series from NovelUpdates bookmarks. */
    fun toggleBookmark() {
        val series = (state.value as? NuSeriesState.Loaded)?.series ?: return
        viewModelScope.launch {
            if (isBookmarked.value) {
                bookmarkDao.delete(slug)
            } else {
                bookmarkDao.upsert(
                    NuBookmarkEntity(
                        slug = slug,
                        url = series.url,
                        title = series.title,
                        coverUrl = series.coverUrl,
                        addedAt = System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    private fun load() {
        viewModelScope.launch {
            _state.value = NuSeriesState.Loading
            runCatching { repository.series(slug) }
                .onSuccess {
                    _state.value = NuSeriesState.Loaded(it)
                    refreshSourceLinks(it)
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Loading series failed", e)
                    _state.value = NuSeriesState.Error(localizedContext.loadErrorMessage(e))
                }
        }
    }

    private fun refreshSourceLinks(series: NuSeries) {
        val groups = buildSet {
            series.releases.forEach {
                add(it.group)
                NovelUpdatesEndpoints.groupSlugFromUrl(it.groupUrl)?.let(::add)
            }
        }
        viewModelScope.launch {
            runCatching { extensionRepository.extensionsForNovelUpdatesGroups(groups) }
                .onSuccess { _sourceLinks.value = it }
        }
    }

    fun install(item: ExtensionItem.Available) {
        coordinator.install(item.remote)
    }

    fun approveTofu() = coordinator.approveTofu()
    fun declineTofu() = coordinator.declineTofu()

    fun claimPendingSystemInstall(file: File): Boolean = coordinator.claimPendingSystemInstall(file)

    /**
     * Called after a system install dialog finishes; refreshes and re-resolves
     * the links so a freshly-installed source flips from "Install" to "Open".
     */
    fun onInstallResult() {
        coordinator.onSystemInstallResult()
        (state.value as? NuSeriesState.Loaded)?.let { refreshSourceLinks(it.series) }
    }

    fun dismissInstallError(pkg: String) {
        coordinator.dismissError(pkg)
    }
}
