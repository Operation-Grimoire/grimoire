package io.grimoire.app.extension

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.BuildConfig
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppPreferences
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.extension.privateext.PrivateExtensionInstaller
import io.grimoire.app.extension.repo.ApkTooLargeException
import io.grimoire.app.extension.repo.ExtensionInstaller
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.GitHubRateLimitException
import io.grimoire.app.extension.repo.HashMismatchException
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed class InstallState {
    data object Queued : InstallState()
    data class Downloading(val bytesRead: Long, val totalBytes: Long) : InstallState()
    data object Verifying : InstallState()
    data object Installing : InstallState()
    data class Error(
        val message: String,
        val canFallbackToSystem: Boolean = false,
    ) : InstallState()
}

/**
 * Pending one-time TOFU (trust-on-first-use) prompt for an unpinned extension
 * from a non-official repository.
 */
data class TofuConfirmationRequest(
    val entry: RemoteExtension,
    val repo: RepoEntity,
    val signerFingerprint: String,
    val allowReinstall: Boolean = false,
)

/**
 * Process-lifetime coordinator for extension installs and updates.
 *
 * Shared by Extensions, NovelUpdates series, and Novel detail screens so
 * installs survive screen navigation, "Update all" uses bounded concurrency
 * (at most 2 downloads in flight, serialized commits), and SYSTEM mode holds a
 * process-lifetime FIFO queue that dequeues only after each system installer
 * activity completes.
 */
@Singleton
class ExtensionInstallCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val modeProvider: suspend () -> ExtensionInstallerMode,
    private val repoResolver: suspend (pkg: String) -> RepoEntity?,
    private val isOfficialRepo: (repoIndexUrl: String) -> Boolean,
    private val systemDownloader: suspend (
        entry: RemoteExtension,
        onProgress: (Long, Long) -> Unit,
    ) -> Result<File>,
    private val privateInstaller: suspend (
        entry: RemoteExtension,
        repo: RepoEntity,
        allowReinstall: Boolean,
        tofuApproved: Boolean,
        onState: (InstallState) -> Unit,
    ) -> Result<ExtensionInfo>,
    private val onPrivateInstalled: suspend () -> Unit,
    private val onSystemInstallFinished: suspend () -> Unit,
    private val errorMapper: (Throwable) -> Pair<String, Boolean>,
    private val tofuDeclinedMessage: () -> String,
    maxConcurrentDownloads: Int = 2,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        appPreferences: AppPreferences,
        extensionInstaller: ExtensionInstaller,
        privateExtensionInstaller: PrivateExtensionInstaller,
        repository: ExtensionRepository,
        extensionTrust: ExtensionTrust,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        modeProvider = { appPreferences.extensionInstaller.changes().first() },
        repoResolver = { pkg -> repository.resolveRepoFor(pkg) },
        isOfficialRepo = { url -> extensionTrust.isOfficialRepo(url) },
        systemDownloader = { entry, onProgress ->
            extensionInstaller.download(entry.url, entry.pkg, entry.sha256, onProgress)
        },
        privateInstaller = { entry, repo, allowReinstall, tofuApproved, onState ->
            privateExtensionInstaller.install(
                entry = entry,
                repo = repo,
                allowReinstall = allowReinstall,
                tofuApproved = tofuApproved,
                onState = onState,
            )
        },
        onPrivateInstalled = { repository.remerge() },
        onSystemInstallFinished = { repository.refresh() },
        errorMapper = { error -> mapInstallError(AppLocale.wrap(context), error) },
        tofuDeclinedMessage = {
            AppLocale.wrap(context).getString(R.string.extension_install_error_tofu_declined)
        },
    )

    private val downloadSemaphore = Semaphore(maxConcurrentDownloads)
    private val commitMutex = Mutex()
    private val systemInstallLock = Any()
    private val systemInstallQueue = ArrayDeque<File>()
    private var activeSystemInstall: File? = null
    private val tofuLock = Any()
    private val tofuQueue = ArrayDeque<TofuConfirmationRequest>()

    private val _installStates = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val installStates: StateFlow<Map<String, InstallState>> = _installStates.asStateFlow()

    /**
     * Head of the FIFO queue of APKs waiting to be handed to Android's system
     * package installer in SYSTEM mode. Null when the queue is empty or while
     * a system installer activity is currently active. Survives Activity
     * recreation and screen navigation without dropping queued APKs.
     */
    private val _pendingSystemInstall = MutableStateFlow<File?>(null)
    val pendingSystemInstall: StateFlow<File?> = _pendingSystemInstall.asStateFlow()

    private val _pendingTofu = MutableStateFlow<TofuConfirmationRequest?>(null)
    val pendingTofu: StateFlow<TofuConfirmationRequest?> = _pendingTofu.asStateFlow()

    private val _rateLimitPrompt = MutableStateFlow(false)
    val rateLimitPrompt: StateFlow<Boolean> = _rateLimitPrompt.asStateFlow()

    fun dismissRateLimitPrompt() {
        _rateLimitPrompt.value = false
    }

    fun dismissError(pkg: String) {
        _installStates.update { it - pkg }
    }

    fun install(
        entry: RemoteExtension,
        repo: RepoEntity? = null,
        allowReinstall: Boolean = false,
        forceSystem: Boolean = false,
    ) {
        enqueue(entry, repo, allowReinstall, tofuApproved = false, forceSystem = forceSystem)
    }

    fun updateAll(items: List<ExtensionItem.Installed>) {
        items.filter { it.hasUpdate }.forEach { item ->
            install(item.remote)
        }
    }

    /** Approves the head TOFU confirmation dialog and retries the private install. */
    fun approveTofu() {
        val request = popTofu() ?: return
        enqueue(
            entry = request.entry,
            explicitRepo = request.repo,
            allowReinstall = request.allowReinstall,
            tofuApproved = true,
            forceSystem = false,
        )
    }

    /** Declines the head TOFU confirmation dialog and surfaces a fallback-capable error. */
    fun declineTofu() {
        val request = popTofu() ?: return
        _installStates.update {
            it + (request.entry.pkg to InstallState.Error(tofuDeclinedMessage(), canFallbackToSystem = true))
        }
    }

    /**
     * Atomically marks [file] as the active in-flight system installer prompt so
     * concurrent screens or activity recreation cannot double-launch it. Returns
     * true iff this caller claimed [file] and should launch the install intent.
     */
    fun claimPendingSystemInstall(file: File): Boolean = synchronized(systemInstallLock) {
        if (activeSystemInstall != null || systemInstallQueue.firstOrNull() != file) {
            return@synchronized false
        }
        activeSystemInstall = file
        _pendingSystemInstall.value = null
        true
    }

    /**
     * Called by UI after a system install activity finishes. Dequeues the
     * completed APK, publishes the next queued APK (if any), and refreshes.
     */
    fun onSystemInstallResult() {
        synchronized(systemInstallLock) {
            val finished = activeSystemInstall
            activeSystemInstall = null
            if (finished != null) {
                if (systemInstallQueue.firstOrNull() == finished) {
                    systemInstallQueue.removeFirst()
                } else {
                    systemInstallQueue.remove(finished)
                }
            }
            _pendingSystemInstall.value = systemInstallQueue.firstOrNull()
        }
        scope.launch { onSystemInstallFinished() }
    }

    private fun enqueue(
        entry: RemoteExtension,
        explicitRepo: RepoEntity?,
        allowReinstall: Boolean,
        tofuApproved: Boolean,
        forceSystem: Boolean,
    ) {
        val pkg = entry.pkg
        val current = _installStates.value[pkg]
        if (current is InstallState.Queued ||
            current is InstallState.Downloading ||
            current is InstallState.Verifying ||
            current is InstallState.Installing
        ) {
            return
        }

        _installStates.update { it + (pkg to InstallState.Queued) }
        scope.launch {
            val mode = if (forceSystem) ExtensionInstallerMode.SYSTEM else modeProvider()
            val repo = explicitRepo ?: repoResolver(pkg) ?: RepoEntity(
                name = ExtensionRepository.DEFAULT_REPO_NAME,
                indexUrl = ExtensionRepository.DEFAULT_REPO_INDEX_URL,
            )

            // Approved owner default D2: custom-repo entries without sha256 fall
            // back to the Android system installer rather than failing hard.
            val useSystem = mode == ExtensionInstallerMode.SYSTEM ||
                (!isOfficialRepo(repo.indexUrl) && entry.sha256.isNullOrBlank())

            if (useSystem) {
                runSystemInstall(entry)
            } else {
                runPrivateInstall(entry, repo, allowReinstall, tofuApproved)
            }
        }
    }

    private suspend fun runSystemInstall(entry: RemoteExtension) {
        val pkg = entry.pkg
        val result = downloadSemaphore.withPermit {
            _installStates.update { it + (pkg to InstallState.Downloading(0L, 0L)) }
            systemDownloader(entry) { read, total ->
                _installStates.update { it + (pkg to InstallState.Downloading(read, total)) }
            }
        }
        result
            .onSuccess { file ->
                _installStates.update { it - pkg }
                enqueueSystemInstall(file)
            }
            .onFailure { error ->
                handleFailure(pkg, error)
            }
    }

    private fun enqueueSystemInstall(file: File) {
        synchronized(systemInstallLock) {
            if (systemInstallQueue.none { it.path == file.path }) {
                systemInstallQueue.addLast(file)
            }
            if (activeSystemInstall == null) {
                _pendingSystemInstall.value = systemInstallQueue.firstOrNull()
            }
        }
    }

    private suspend fun runPrivateInstall(
        entry: RemoteExtension,
        repo: RepoEntity,
        allowReinstall: Boolean,
        tofuApproved: Boolean,
    ) {
        val pkg = entry.pkg
        val result = downloadSemaphore.withPermit {
            privateInstaller(entry, repo, allowReinstall, tofuApproved) { state ->
                _installStates.update { it + (pkg to state) }
            }
        }
        result
            .onSuccess {
                commitMutex.withLock { onPrivateInstalled() }
                _installStates.update { it - pkg }
            }
            .onFailure { error ->
                if (error is ExtensionInstallException &&
                    error.reason == ExtensionInstallFailureReason.TOFU_REQUIRED
                ) {
                    _installStates.update { it - pkg }
                    pushTofu(
                        TofuConfirmationRequest(
                            entry = entry,
                            repo = repo,
                            signerFingerprint = error.signerFingerprint.orEmpty(),
                            allowReinstall = allowReinstall,
                        ),
                    )
                } else {
                    handleFailure(pkg, error)
                }
            }
    }

    private fun handleFailure(pkg: String, error: Throwable) {
        if (error is GitHubRateLimitException) {
            _rateLimitPrompt.value = true
        }
        val (message, canFallback) = errorMapper(error)
        _installStates.update { it + (pkg to InstallState.Error(message, canFallbackToSystem = canFallback)) }
    }

    private fun pushTofu(request: TofuConfirmationRequest) {
        synchronized(tofuLock) {
            if (tofuQueue.none { it.entry.pkg == request.entry.pkg }) {
                tofuQueue.addLast(request)
                _pendingTofu.value = tofuQueue.firstOrNull()
            }
        }
    }

    private fun popTofu(): TofuConfirmationRequest? = synchronized(tofuLock) {
        val removed = tofuQueue.removeFirstOrNull()
        _pendingTofu.value = tofuQueue.firstOrNull()
        removed
    }

    companion object {
        internal fun mapInstallError(context: Context, error: Throwable): Pair<String, Boolean> =
            when (error) {
                is HashMismatchException ->
                    context.getString(R.string.error_verification_failed) to false
                is ApkTooLargeException ->
                    context.getString(R.string.extension_install_error_too_large) to false
                is GitHubRateLimitException ->
                    context.getString(R.string.extensions_rate_limit_title) to false
                is ExtensionInstallException -> when (error.reason) {
                    ExtensionInstallFailureReason.MISSING_SHA256 ->
                        context.getString(R.string.extension_install_error_missing_sha256) to true
                    ExtensionInstallFailureReason.HASH_MISMATCH ->
                        context.getString(R.string.error_verification_failed) to false
                    ExtensionInstallFailureReason.CORRUPT_APK ->
                        context.getString(R.string.extension_install_error_corrupt) to false
                    ExtensionInstallFailureReason.PACKAGE_MISMATCH,
                    ExtensionInstallFailureReason.INDEX_MISMATCH ->
                        context.getString(R.string.extension_install_error_index_mismatch) to false
                    ExtensionInstallFailureReason.NOT_AN_EXTENSION,
                    ExtensionInstallFailureReason.NO_CODE ->
                        context.getString(R.string.extension_install_error_not_extension) to false
                    ExtensionInstallFailureReason.NATIVE_LIBS_NOT_ALLOWED ->
                        context.getString(R.string.extension_install_error_native_libs) to true
                    ExtensionInstallFailureReason.API_INCOMPATIBLE -> {
                        val req = error.requiredApi
                        val msg = if (req != null) {
                            context.getString(R.string.extension_api_required, req, BuildConfig.EXTENSIONS_API_VERSION)
                        } else {
                            context.getString(R.string.extension_install_error_api_incompatible)
                        }
                        msg to false
                    }
                    ExtensionInstallFailureReason.UNSIGNED ->
                        context.getString(R.string.extension_install_error_unsigned) to true
                    ExtensionInstallFailureReason.SIGNER_MISMATCH ->
                        context.getString(R.string.extension_install_error_signer_mismatch) to true
                    ExtensionInstallFailureReason.TOFU_REQUIRED ->
                        context.getString(R.string.extension_install_error_tofu_declined) to true
                    ExtensionInstallFailureReason.DOWNGRADE ->
                        context.getString(R.string.extension_install_error_downgrade) to false
                    ExtensionInstallFailureReason.ALREADY_INSTALLED ->
                        context.getString(R.string.extension_install_error_already_installed) to false
                    ExtensionInstallFailureReason.FILE_TOO_LARGE ->
                        context.getString(R.string.extension_install_error_too_large) to false
                    ExtensionInstallFailureReason.COMMIT_FAILED ->
                        context.getString(R.string.extension_install_error_commit_failed) to false
                }
                else -> (error.message ?: context.getString(R.string.error_download_failed)) to false
            }
    }
}
