package io.grimoire.app.ui.screen.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.auth.github.GitHubAuthStore
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppLanguagePreferences
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.UninstallPlan
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/** Which extensions section the user is viewing on the Extensions screen. */
enum class ExtensionSection { ALL, INSTALLED, AVAILABLE, UPDATES }

/** Adult-content (18+) filter on the Extensions screen. */
enum class AdultFilter { ALL, HIDE, ONLY }

@HiltViewModel
class ExtensionsViewModel @Inject constructor(
    private val repository: ExtensionRepository,
    private val coordinator: ExtensionInstallCoordinator,
    private val extensionManager: ExtensionManager,
    appLanguages: AppLanguagePreferences,
    githubAuthStore: GitHubAuthStore,
) : ViewModel() {

    val items: StateFlow<List<ExtensionItem>> = repository.items
    val isFetching: StateFlow<Boolean> = repository.isFetching
    val failedRepos: StateFlow<List<RepoEntity>> = repository.failedRepos
    val authRequiredRepos: StateFlow<List<RepoEntity>> = repository.authRequiredRepos

    /** Login of the currently-connected GitHub account, or null if disconnected. */
    val githubLogin: StateFlow<String?> = githubAuthStore.account
        .map { it?.login }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            githubAuthStore.account.value?.login,
        )

    /** Null until the saved repositories have been read. */
    val repos: StateFlow<List<RepoEntity>?> = repository.reposFlow
        .stateIn<List<RepoEntity>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val installStates: StateFlow<Map<String, InstallState>> = coordinator.installStates
    val pendingSystemInstall: StateFlow<File?> = coordinator.pendingSystemInstall
    val pendingTofu: StateFlow<TofuConfirmationRequest?> = coordinator.pendingTofu

    /** FIFO queue of package names awaiting sequential Android system uninstall dialogs. */
    private val _pendingSystemUninstalls = MutableStateFlow<List<String>>(emptyList())
    val pendingSystemUninstalls: StateFlow<List<String>> = _pendingSystemUninstalls.asStateFlow()

    /**
     * True when a GitHub 403 rate limit was hit (during refresh or a download).
     * The screen shows a prompt to connect GitHub / try later; dismissing it
     * clears this until the next time the limit is hit.
     */
    private val _rateLimitPrompt = MutableStateFlow(false)
    val rateLimitPrompt: StateFlow<Boolean> = _rateLimitPrompt.asStateFlow()

    private val _nameFilter = MutableStateFlow("")
    val nameFilter: StateFlow<String> = _nameFilter.asStateFlow()

    private val contentLanguages = appLanguages.enabled.changes()
        .map { languages -> languages.mapTo(mutableSetOf()) { languageKey(it.code) } as Set<String> }

    /** The languages chosen on this page. It lasts one visit and never changes the setting; null = follow it. */
    private val chosenLanguages = MutableStateFlow<Set<String>?>(null)
    val languagesChosen: StateFlow<Boolean> = chosenLanguages.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Languages the available extensions are narrowed to: the content languages unless others are chosen here. Empty = every language. */
    private val languages = combine(chosenLanguages, contentLanguages) { chosen, content -> chosen ?: content }
    val languageFilter: StateFlow<Set<String>> = languages
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _adultFilter = MutableStateFlow(AdultFilter.ALL)
    val adultFilter: StateFlow<AdultFilter> = _adultFilter.asStateFlow()

    private val _section = MutableStateFlow(ExtensionSection.ALL)
    val section: StateFlow<ExtensionSection> = _section.asStateFlow()

    fun setNameFilter(query: String) { _nameFilter.value = query }
    fun setAdultFilter(value: AdultFilter) { _adultFilter.value = value }
    fun setSection(value: ExtensionSection) { _section.value = value }

    fun toggleLanguage(code: String) {
        val current = languageFilter.value
        chosenLanguages.value = if (code in current) current - code else current + code
    }
    fun showAllLanguages() { chosenLanguages.value = emptySet() }

    fun clearFilters() {
        _nameFilter.value = ""
        chosenLanguages.value = null
        _adultFilter.value = AdultFilter.ALL
        _section.value = ExtensionSection.ALL
    }

    /** Null until the installed extensions have been scanned once. */
    @OptIn(FlowPreview::class)
    val ui: StateFlow<ExtensionsUi?> = combine(
        combine(repository.loaded, items) { loaded, items -> items.takeIf { loaded } },
        _nameFilter.debounce(120L),
        // Not languageFilter, which starts empty: the list waits for the setting instead of changing after it.
        languages,
        _adultFilter,
    ) { items, query, languages, adult ->
        items?.let { projectExtensions(it, query, languages, adult) }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Download/install every installed extension that has a newer version available. */
    fun updateAll() {
        coordinator.updateAll(items.value.filterIsInstance<ExtensionItem.Installed>())
    }

    init {
        refresh()
        viewModelScope.launch {
            repository.rateLimited.collect { if (it) _rateLimitPrompt.value = true }
        }
        viewModelScope.launch {
            coordinator.rateLimitPrompt.collect { if (it) _rateLimitPrompt.value = true }
        }
    }

    fun dismissRateLimitPrompt() {
        _rateLimitPrompt.value = false
        coordinator.dismissRateLimitPrompt()
    }

    fun refresh() {
        viewModelScope.launch { repository.refresh() }
    }

    fun installOrUpdate(item: ExtensionItem) {
        when (item) {
            is ExtensionItem.Available -> coordinator.install(item.remote)
            is ExtensionItem.Installed -> coordinator.install(item.remote)
            is ExtensionItem.InstalledOnly -> Unit
        }
    }

    fun installWithSystemInstaller(item: ExtensionItem) {
        val remote = when (item) {
            is ExtensionItem.Available -> item.remote
            is ExtensionItem.Installed -> item.remote
            is ExtensionItem.InstalledOnly -> return
        }
        coordinator.install(remote, forceSystem = true)
    }

    fun approveTofu() = coordinator.approveTofu()
    fun declineTofu() = coordinator.declineTofu()

    fun claimPendingSystemInstall(file: File): Boolean = coordinator.claimPendingSystemInstall(file)

    /** Called by the Screen's ActivityResult callback after a system install dialog finishes. */
    fun onInstallResult() = coordinator.onSystemInstallResult()

    fun dismissInstallError(pkg: String) = coordinator.dismissError(pkg)

    /** Removes an extension using [ExtensionManager.uninstall] (private delete and/or system uninstall). */
    fun removeExtension(pkg: String) {
        viewModelScope.launch {
            when (val plan = extensionManager.uninstall(pkg)) {
                UninstallPlan.RemovedPrivately -> repository.remerge()
                is UninstallPlan.LaunchSystemUninstall -> {
                    if (plan.removedPrivateCopyFirst) repository.remerge()
                    enqueueSystemUninstalls(listOf(plan.packageName))
                }
                UninstallPlan.NotFound -> repository.remerge()
            }
        }
    }

    /** Removes only the Grimoire-private copy for [pkg] (e.g., to clear a signer conflict). */
    fun removePrivateCopyOnly(pkg: String) {
        viewModelScope.launch {
            extensionManager.removePrivateCopyOnly(pkg)
            repository.remerge()
        }
    }

    /** Queues one or more Android app copies for sequential system uninstall dialogs. */
    fun removeSystemAppCopies(packages: List<String>) {
        enqueueSystemUninstalls(packages)
    }

    private fun enqueueSystemUninstalls(packages: List<String>) {
        if (packages.isEmpty()) return
        _pendingSystemUninstalls.update { current ->
            val existing = current.toSet()
            current + packages.filter { it !in existing }
        }
    }

    /** Called by the Screen after a queued `ACTION_UNINSTALL_PACKAGE` dialog closes. */
    fun onSystemUninstallResult(pkg: String) {
        _pendingSystemUninstalls.update { list ->
            if (list.firstOrNull() == pkg) list.drop(1) else list.filterNot { it == pkg }
        }
        viewModelScope.launch {
            extensionManager.refresh()
            repository.remerge()
        }
    }

    fun addRepo(name: String, url: String) {
        viewModelScope.launch {
            repository.addRepo(name.trim(), url.trim())
            repository.refresh()
        }
    }

    fun updateRepo(repo: RepoEntity, name: String, url: String) {
        viewModelScope.launch {
            repository.updateRepo(repo.copy(name = name.trim(), indexUrl = url.trim()))
            repository.refresh()
        }
    }

    fun toggleRepo(repo: RepoEntity) {
        viewModelScope.launch {
            repository.updateRepo(repo.copy(enabled = !repo.enabled))
            repository.refresh()
        }
    }

    fun deleteRepo(repo: RepoEntity) {
        viewModelScope.launch {
            repository.deleteRepo(repo)
            repository.refresh()
        }
    }
}
