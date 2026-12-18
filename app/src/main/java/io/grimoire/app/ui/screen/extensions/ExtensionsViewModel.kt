package io.grimoire.app.ui.screen.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.api.model.lang.Language
import io.grimoire.app.auth.github.GitHubAuthStore
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppLanguagePreferences
import io.grimoire.app.data.preferences.stateIn
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.ExtensionOrigin
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.TofuConfirmationRequest
import io.grimoire.app.extension.UninstallPlan
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.util.ContentLanguages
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

/**
 * Name/language-filtered, partitioned extension lists plus the available
 * language codes (for the chips), pending update count, and packages that still
 * have a shadowed Android app copy alongside a newer Grimoire-private copy.
 */
data class ExtensionsUi(
    val installed: List<ExtensionItem> = emptyList(),
    val available: List<ExtensionItem> = emptyList(),
    val updates: List<ExtensionItem> = emptyList(),
    val languages: List<String> = emptyList(),
    val updateCount: Int = 0,
    val shadowedSharedPackages: List<String> = emptyList(),
)

@HiltViewModel
class ExtensionsViewModel @Inject constructor(
    private val repository: ExtensionRepository,
    private val coordinator: ExtensionInstallCoordinator,
    private val appLanguages: AppLanguagePreferences,
    private val extensionManager: ExtensionManager,
    githubAuthStore: GitHubAuthStore,
) : ViewModel() {

    val items: StateFlow<List<ExtensionItem>> = repository.items
    val isFetching: StateFlow<Boolean> = repository.isFetching
    val fetchError: StateFlow<String?> = repository.fetchError
    val authRequiredRepos: StateFlow<List<RepoEntity>> = repository.authRequiredRepos

    /** Login of the currently-connected GitHub account, or null if disconnected. */
    val githubLogin: StateFlow<String?> = githubAuthStore.account
        .map { it?.login }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            githubAuthStore.account.value?.login,
        )

    val repos: StateFlow<List<RepoEntity>> = repository.reposFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val installStates: StateFlow<Map<String, InstallState>> = coordinator.installStates
    val pendingSystemInstall: StateFlow<File?> = coordinator.pendingSystemInstall
    val pendingTofu: StateFlow<TofuConfirmationRequest?> = coordinator.pendingTofu

    /** FIFO queue of package names awaiting sequential Android system uninstall dialogs. */
    private val _pendingSystemUninstalls = MutableStateFlow<List<String>>(emptyList())
    val pendingSystemUninstalls: StateFlow<List<String>> = _pendingSystemUninstalls.asStateFlow()

    /**
     * Packages whose Grimoire-private copy was removed during a "remove both"
     * uninstall, where the user cancelled the follow-up Android app uninstall
     * dialog — surfaced on the row as "Old version still installed as an Android app".
     */
    private val _cancelledSharedRemovals = MutableStateFlow<Set<String>>(emptySet())
    val cancelledSharedRemovals: StateFlow<Set<String>> = _cancelledSharedRemovals.asStateFlow()

    private val removedPrivateBeforeSystemUninstall = HashSet<String>()

    /**
     * True when a GitHub 403 rate limit was hit (during refresh or a download).
     * The screen shows a prompt to connect GitHub / try later; dismissing it
     * clears this until the next time the limit is hit.
     */
    private val _rateLimitPrompt = MutableStateFlow(false)
    val rateLimitPrompt: StateFlow<Boolean> = _rateLimitPrompt.asStateFlow()

    private val _nameFilter = MutableStateFlow("")
    val nameFilter: StateFlow<String> = _nameFilter.asStateFlow()

    /**
     * The app-wide content-language selection — the same single list the Browse
     * settings picker edits and multi-language sources filter by. Editing it
     * here (via the chips) edits it everywhere. Empty = show all.
     */
    val enabledLanguages: StateFlow<Set<Language>> =
        appLanguages.enabled.stateIn(viewModelScope)

    private val _adultFilter = MutableStateFlow(AdultFilter.ALL)
    val adultFilter: StateFlow<AdultFilter> = _adultFilter.asStateFlow()

    private val _section = MutableStateFlow(ExtensionSection.ALL)
    val section: StateFlow<ExtensionSection> = _section.asStateFlow()

    fun setNameFilter(query: String) { _nameFilter.value = query }
    fun setAdultFilter(value: AdultFilter) { _adultFilter.value = value }
    fun setSection(value: ExtensionSection) { _section.value = value }

    fun toggleLanguage(lang: String, allLanguages: List<String>) = viewModelScope.launch {
        val language = ContentLanguages.parse(lang) ?: return@launch
        val current = enabledLanguages.value.ifEmpty {
            allLanguages.mapNotNullTo(mutableSetOf()) { ContentLanguages.parse(it) }
        }
        val next = if (language in current) current - language else current + language
        appLanguages.enabled.set(next)
        extensionManager.reapplyAllPreferences()
    }

    /** Reset the global selection to "no filter — every language". */
    fun clearLanguageFilter() = viewModelScope.launch {
        appLanguages.enabled.set(emptySet())
        extensionManager.reapplyAllPreferences()
    }

    @OptIn(FlowPreview::class)
    val ui: StateFlow<ExtensionsUi> = combine(
        items,
        _nameFilter.debounce(120L),
        enabledLanguages,
        _adultFilter,
    ) { all, query, enabledLangs, adultFilter ->
        val q = query.trim()
        fun matchesLanguage(code: String): Boolean {
            if (enabledLangs.isEmpty()) return true
            val lang = Language.fromCode(code)
            return lang == Language.MULTI || lang == Language.UNKNOWN || lang in enabledLangs
        }
        fun matches(item: ExtensionItem): Boolean =
            (q.isBlank() || item.name.contains(q, ignoreCase = true)) &&
                matchesLanguage(item.lang) &&
                when (adultFilter) {
                    AdultFilter.ALL -> true
                    AdultFilter.HIDE -> !item.isAdult
                    AdultFilter.ONLY -> item.isAdult
                }

        val languages = all.map { it.lang.lowercase() }
            .filter { it != "all" }
            .distinct()
            .sorted()
        val updateCount = all.filterIsInstance<ExtensionItem.Installed>().count { it.hasUpdate }
        val shadowedSharedPackages = all
            .filter { it.hasShadowedSharedCopy }
            .map { it.packageName }

        val installed = (all.filterIsInstance<ExtensionItem.Installed>() +
            all.filterIsInstance<ExtensionItem.InstalledOnly>())
            .filter(::matches)
            .sortedBy { it.name.lowercase() }
        val available = all.filterIsInstance<ExtensionItem.Available>()
            .filter(::matches)
            .sortedBy { it.name.lowercase() }
        val updates = installed.filter { it is ExtensionItem.Installed && it.hasUpdate }

        ExtensionsUi(
            installed = installed,
            available = available,
            updates = updates,
            languages = languages,
            updateCount = updateCount,
            shadowedSharedPackages = shadowedSharedPackages,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ExtensionsUi())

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

    fun install(item: ExtensionItem.Available) {
        coordinator.install(item.remote)
    }

    fun update(item: ExtensionItem.Installed) {
        coordinator.install(item.remote)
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
                UninstallPlan.RemovedPrivately -> {
                    _cancelledSharedRemovals.update { it - pkg }
                    repository.remerge()
                }
                is UninstallPlan.LaunchSystemUninstall -> {
                    if (plan.removedPrivateCopyFirst) {
                        removedPrivateBeforeSystemUninstall.add(pkg)
                        repository.remerge()
                    }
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
            val stillInstalled = extensionManager.findInstalledInfo(pkg)
            val wasBothRemoval = removedPrivateBeforeSystemUninstall.remove(pkg)
            if (stillInstalled != null && stillInstalled.origin == ExtensionOrigin.SHARED && wasBothRemoval) {
                _cancelledSharedRemovals.update { it + pkg }
            } else if (stillInstalled == null || stillInstalled.origin == ExtensionOrigin.PRIVATE) {
                _cancelledSharedRemovals.update { it - pkg }
            }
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
