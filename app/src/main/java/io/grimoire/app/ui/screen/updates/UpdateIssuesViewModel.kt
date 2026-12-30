package io.grimoire.app.ui.screen.updates

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.sourceIdFor
import io.grimoire.app.data.libraryupdate.LibraryUpdater
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.whileShelvesVisible
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.LoadedExtension
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class UpdateIssuesViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val updateIssueDao: UpdateIssueDao,
    private val updater: LibraryUpdater,
    private val access: LibraryAccess,
    private val extensionManager: ExtensionManager,
    extensionRepository: ExtensionRepository,
    authManager: HiddenCategoriesAuthManager,
) : ViewModel() {

    /** Null until loaded, so the screen doesn't call the list empty too early. */
    internal val sources: StateFlow<List<SourceProblems>?> = combine(
        authManager.isUnlocked.map { !it }.distinctUntilChanged().flatMapLatest(updateIssueDao::getAllWithSource),
        combine(extensionManager.extensions, extensionRepository.items, ::sourceDetails).distinctUntilChanged(),
        ::groupBySource,
    )
        .flowOn(Dispatchers.Default)
        .stateIn<List<SourceProblems>?>(viewModelScope, whileShelvesVisible(authManager.isUnlocked), null)

    /** Novel ids that wait for a retry or have one in flight. Their rows show a spinner. */
    private val _retrying = MutableStateFlow<Set<Long>>(emptySet())
    val retrying: StateFlow<Set<Long>> = _retrying.asStateFlow()

    /** Updates the novels one by one. A clean update removes the row. */
    fun retry(novelIds: List<Long>) {
        val targets = novelIds - _retrying.value
        if (targets.isEmpty()) return
        _retrying.update { it + targets }
        viewModelScope.launch {
            for (id in targets) {
                try {
                    updater.updateNovel(id)
                } finally {
                    _retrying.update { it - id }
                }
            }
        }
    }

    fun retryAll() = retry(sources.value.orEmpty().flatMap { it.novelIds })

    /** The source whose website or extension page the user has open. */
    private var leftToFix: SourceProblems? = null

    internal val websiteVisible = access.watchPage(
        viewModelScope, savedStateHandle.getStateFlow("websiteBook", -1L),
        started = SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
        legacyWebsite = true,
    )

    internal fun leaveToFix(source: SourceProblems) {
        leftToFix = source
        val fix = source.fix
        if (fix is SourceFix.OpenWebsite) savedStateHandle["websiteBook"] = fix.novelId
    }

    /** Back on the list: updates the novels of the source the user went to fix. */
    fun onShown() {
        val source = leftToFix ?: return
        leftToFix = null
        val stillMissing = source.fix == SourceFix.Install &&
            extensionManager.extensions.value.none { it.id == source.sourceId && it.source != null }
        if (!stillMissing) retry(source.novelIds)
    }

    /** Hides the problems until the novels update cleanly or have different ones. */
    fun dismiss(novelIds: List<Long>) {
        viewModelScope.launch { updateIssueDao.dismissAll(access.visibleIds(novelIds.toSet()).toList()) }
    }

    fun dismissAll() = dismiss(sources.value.orEmpty().flatMap { it.novelIds })
}

/** Repositories also list sources that are not installed, which is where those get their names. */
private fun sourceDetails(installed: List<LoadedExtension>, listed: List<ExtensionItem>): Map<Long, SourceDetails> =
    listed.associate { sourceIdFor(it.packageName) to SourceDetails(it.packageName, it.name) } +
        installed.associate { extension ->
            extension.id to SourceDetails(
                packageName = extension.info.packageName,
                name = extension.info.label,
                baseUrl = extension.source?.javaClass?.getAnnotation(SourceInfo::class.java)?.baseUrl,
                installed = extension.source != null,
            )
        }
