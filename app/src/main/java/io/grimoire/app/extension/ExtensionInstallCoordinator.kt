package io.grimoire.app.extension

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppPreferences
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.domain.auth.HiddenRelock
import io.grimoire.app.domain.auth.OfferInstallTrip
import io.grimoire.app.extension.privateext.PrivateExtensionInstaller
import io.grimoire.app.extension.repo.ApkTooLargeException
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.GitHubRateLimitException
import io.grimoire.app.extension.repo.HashMismatchException
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ExtensionInstall"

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

class TofuConfirmationRequest(
    val entries: List<RemoteExtension>,
    val repo: RepoEntity,
    val signerFingerprint: String,
) {
    internal val answer = kotlinx.coroutines.CompletableDeferred<Boolean>()
}

/** A batch owns its files until commit or transfer to the system FIFO. */
@Singleton
class ExtensionInstallCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val modeProvider: suspend () -> ExtensionInstallerMode,
    private val repoResolver: suspend (RemoteExtension) -> RepoEntity?,
    private val isOfficialRepo: (String) -> Boolean,
    private val stage: suspend (InstallSelection, (InstallState) -> Unit) -> StagedExtension,
    private val recheck: suspend (StagedExtension) -> Unit,
    private val trusted: suspend (String, String) -> Boolean,
    private val approve: suspend (String, String) -> Unit,
    private val commit: suspend (StagedExtension, SigningGroup?) -> Unit,
    private val systemCopy: (String) -> ExistingExtensionCopy?,
    private val onSystemInstallFinished: suspend () -> Unit,
    private val errorMapper: (Throwable) -> Pair<String, Boolean>,
    private val guardFor: suspend (RepoEntity, InstallGuard) -> InstallGuard = { _, guard -> guard },
    lock: () -> Mutex = { Mutex() },
    private val lane: io.grimoire.app.data.sync.AndroidExtensionLane? = null,
    private val offerTrip: OfferInstallTrip? = null,
) {
    // The activity hosts results even when no extension screen is visible. Attaching
    // its launcher must not construct the repository, installer or settings.
    @Inject constructor(
        @ApplicationContext context: Context,
        appPreferences: dagger.Lazy<AppPreferences>,
        installer: dagger.Lazy<PrivateExtensionInstaller>,
        parser: dagger.Lazy<ExtensionPackageParser>,
        repository: dagger.Lazy<ExtensionRepository>,
        trust: dagger.Lazy<ExtensionTrust>,
        lane: io.grimoire.app.data.sync.AndroidExtensionLane,
        relock: HiddenRelock,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        modeProvider = { appPreferences.get().extensionInstaller.changes().first() },
        repoResolver = { repository.get().resolveRepoFor(it) },
        isOfficialRepo = { trust.get().isOfficialRepo(it) },
        guardFor = { repo, guard -> repository.get().access.guard(repo, guard) },
        lock = { repository.get().access.lock },
        lane = lane,
        offerTrip = relock,
        stage = { selection, progress -> installer.get().stage(selection, progress) },
        recheck = { installer.get().recheck(it) },
        trusted = { address, key -> trust.get().trustsKey(address, key) },
        approve = { address, key -> trust.get().approveKey(address, key) },
        commit = { apk, approval -> installer.get().commit(apk, approval); repository.get().remerge() },
        systemCopy = { parser.get().getInstalledPackageSummary(context.packageManager, it) },
        onSystemInstallFinished = { repository.get().refresh() },
        errorMapper = { error -> mapInstallError(AppLocale.wrap(context), error) },
    )

    private val sourceLock by lazy(lock)
    private val downloads = Semaphore(2)
    private val batches = Mutex()
    private val systemInstallQueue = ArrayDeque<StagedExtension>()
    private val _nextName = MutableStateFlow<String?>(null)
    val nextName = _nextName.asStateFlow()
    private var active: StagedExtension? = null
    private val _installStates = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val installStates = _installStates.asStateFlow()
    private val _pendingSystemInstall = MutableStateFlow<File?>(null)
    val pendingSystemInstall = _pendingSystemInstall.asStateFlow()
    private val _pendingTofu = MutableStateFlow<TofuConfirmationRequest?>(null)
    val pendingTofu = _pendingTofu.asStateFlow()
    private val _rateLimitPrompt = MutableStateFlow(false)
    val rateLimitPrompt = _rateLimitPrompt.asStateFlow()

    fun dismissRateLimitPrompt() { _rateLimitPrompt.value = false }

    fun dismissError(pkg: String) {
        _installStates.update { if (it[pkg] is InstallState.Error) it - pkg else it }
    }

    fun install(
        entry: RemoteExtension,
        repo: RepoEntity? = null,
        allowReinstall: Boolean = false,
        forceSystem: Boolean = false,
    ) = installBatch(listOf(entry), repo, allowReinstall, forceSystem)

    fun updateAll(items: List<ExtensionItem.Installed>) =
        installBatch(items.filter { it.hasUpdate }.map { it.remote })

    // An old failure or cancellation must never write into a retried package's state.
    private val owners = mutableMapOf<String, Any>()
    private val queueWatchers = mutableMapOf<File, Job>()

    @Synchronized
    fun installBatch(
        entries: List<RemoteExtension>,
        repo: RepoEntity? = null,
        allowReinstall: Boolean = false,
        forceSystem: Boolean = false,
        isCurrent: InstallGuard = InstallGuard { true },
        session: ExtensionInstallSession? = null,
    ) {
        val owner = Any()
        val selected = entries.distinctBy { it.pkg }.filterNot { owners.containsKey(it.pkg) }
        if (selected.isEmpty()) return
        val mutations = selected.associate { it.pkg to lane?.capture() }
        selected.forEach { owners[it.pkg] = owner }
        _installStates.update { it + selected.associate { entry -> entry.pkg to InstallState.Queued } }
        val batch = scope.launch(session?.job ?: EmptyCoroutineContext) {
            val owned = java.util.concurrent.ConcurrentLinkedQueue<StagedExtension>()
            try {
                val verified = coroutineScope {
                    selected.map { entry ->
                        async {
                            attempt(entry.pkg, owner) {
                                val source = repo ?: requireNotNull(repoResolver(entry))
                                val guard = guardFor(source, isCurrent)
                                val system = forceSystem || modeProvider() == ExtensionInstallerMode.SYSTEM ||
                                    (!isOfficialRepo(source.indexUrl) && entry.sha256.isNullOrBlank())
                                val selection = InstallSelection(entry, source, allowReinstall, system, guard, session, owner, mutations[entry.pkg])
                                selection.whileCurrent {
                                    downloads.withPermit {
                                        selection.requireCurrent()
                                        stage(selection) { publish(entry.pkg, owner, it) }.also { owned.add(it) }
                                    }
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                batches.withLock {
                    val accepted = mutableSetOf<StagedExtension>()
                    for ((identity, group) in verified.groupBy { it.group }) {
                        val (url, key) = identity
                        val first = group.first()
                        val alreadyTrusted = attempt(first.entry.pkg, owner) { trusted(url, key) } ?: continue
                        val approved = attempt(first.entry.pkg, owner) {
                            first.selection.requireCurrent()
                            alreadyTrusted || first.selection.whileCurrent { ask(group, key) }
                        } == true
                        var recorded = alreadyTrusted
                        for (apk in group) {
                            val pkg = apk.entry.pkg
                            if (approved) attempt(pkg, owner) {
                                apk.selection.requireCurrent()
                                recheck(apk)
                                sourceLock.withLock {
                                    apk.selection.requireCurrent()
                                    publish(pkg, owner, InstallState.Installing)
                                    if (apk.selection.system) {
                                        accepted.add(apk)
                                    } else {
                                        optional { apk.selection.mutation?.let { lane?.prepare(it, apk) } }
                                        try {
                                            commit(apk, identity.takeUnless { alreadyTrusted })
                                        } catch (failure: Exception) {
                                            discardAttempt(apk)
                                            throw failure
                                        }
                                        if (!recorded && apk.selection.isCurrent()) {
                                            approve(url, key)
                                            recorded = true
                                        }
                                        optional { apk.selection.mutation?.let { lane?.installed(it, apk) } }
                                    }
                                }
                            }
                            if (apk !in accepted) {
                                owned.remove(apk)
                                release(apk)
                            }
                        }
                    }
                    synchronized(this@ExtensionInstallCoordinator) {
                        for (apk in verified.filter { it in accepted && it.selection.isCurrent() }) {
                            systemInstallQueue.addLast(apk)
                            owned.remove(apk)
                            watchQueued(apk)
                        }
                        publishHead()
                    }
                }
            } finally {
                owned.forEach(::release)
            }
        }
        batch.invokeOnCompletion { cause ->
            if (cause != null) {
                synchronized(this@ExtensionInstallCoordinator) {
                    selected.forEach { entry ->
                        if (active?.entry?.pkg != entry.pkg && systemInstallQueue.none { it.entry.pkg == entry.pkg }) {
                            finish(entry.pkg, owner)
                        }
                    }
                }
            }
        }
    }

    private suspend fun <T> InstallSelection.whileCurrent(block: suspend () -> T): T = coroutineScope {
        val work = async(start = CoroutineStart.LAZY) { block() }
        val watcher = launch {
            guard.updates().firstOrNull { !isCurrent() }?.let { work.cancel() }
        }
        try {
            work.await()
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw StaleInstall()
        } finally {
            watcher.cancel()
        }
    }

    private fun watchQueued(apk: StagedExtension) {
        val watcher = scope.launch(start = CoroutineStart.LAZY) {
            apk.selection.guard.updates().firstOrNull { !apk.selection.isCurrent() } ?: return@launch
            synchronized(this@ExtensionInstallCoordinator) { discardQueued { it === apk } }
        }
        queueWatchers[apk.file] = watcher
        watcher.start()
    }

    suspend fun cancelSession(session: ExtensionInstallSession) {
        session.job.cancelAndJoin()
        synchronized(this@ExtensionInstallCoordinator) { discardQueued { it.selection.session === session } }
    }

    private fun discardQueued(matches: (StagedExtension) -> Boolean) {
        systemInstallQueue.removeAll { apk ->
            if (!matches(apk)) return@removeAll false
            queueWatchers.remove(apk.file)?.cancel()
            release(apk)
            true
        }
        if (_nextName.value != null) _nextName.value = systemInstallQueue.firstOrNull()?.entry?.name
        publishHead()
    }

    @Synchronized
    private fun publish(pkg: String, owner: Any, state: InstallState) {
        if (owners[pkg] === owner) _installStates.update { it + (pkg to state) }
    }

    @Synchronized
    private fun finish(pkg: String, owner: Any, failure: Exception? = null) {
        if (owners[pkg] !== owner) return
        owners.remove(pkg)
        if (failure == null || failure is StaleInstall) {
            _installStates.update { it - pkg }
        } else {
            if (failure is GitHubRateLimitException) _rateLimitPrompt.value = true
            val (message, fallback) = errorMapper(failure)
            _installStates.update { it + (pkg to InstallState.Error(message, fallback)) }
        }
    }

    private fun release(apk: StagedExtension, failure: Exception? = null) {
        apk.file.delete()
        finish(apk.entry.pkg, apk.selection.owner, failure)
    }

    private suspend fun <T> attempt(pkg: String, owner: Any, action: suspend () -> T): T? = try {
        action()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        finish(pkg, owner, error)
        null
    }

    private suspend fun ask(group: List<StagedExtension>, key: String): Boolean {
        val request = TofuConfirmationRequest(group.map { it.entry }, group.first().repo, formatSignerFingerprint(key))
        _pendingTofu.value = request
        return try {
            request.answer.await()
        } finally {
            _pendingTofu.value = null
        }
    }

    fun answer(request: TofuConfirmationRequest, accepted: Boolean) {
        if (request === pendingTofu.value) request.answer.complete(accepted)
    }

    private fun publishHead() {
        _pendingSystemInstall.value = if (active == null && _nextName.value == null) systemInstallQueue.firstOrNull()?.file else null
    }

    private suspend fun optional(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A sync failure cannot turn a local installation into an error.
        }
    }

    private suspend fun discardAttempt(apk: StagedExtension) {
        val ticket = apk.selection.mutation ?: return
        withContext(kotlinx.coroutines.NonCancellable) { optional { lane?.discard(ticket, apk.entry.pkg) } }
    }

    /** Claim and dispatch on the activity thread in a single, non-suspending step. */
    suspend fun handOff(file: File, launch: (File) -> Unit): Boolean {
        val head = synchronized(this@ExtensionInstallCoordinator) {
            systemInstallQueue.firstOrNull()?.takeIf { active == null && it.file == file }
        } ?: return false
        try {
            withContext(Dispatchers.IO) { recheck(head) }
            return sourceLock.withLock {
                var sent = false
                var trip: OfferInstallTrip? = null
                try {
                    optional { head.selection.mutation?.let { lane?.prepare(it, head) } }
                    currentCoroutineContext().ensureActive()
                    synchronized(this@ExtensionInstallCoordinator) {
                        if (active != null || systemInstallQueue.firstOrNull() !== head) return false
                        head.selection.requireCurrent()
                        // Only an offer has a session. Any other install leaves the lock as it is.
                        if (head.selection.session != null) trip = offerTrip?.also { it.started() }
                        launch(file)
                        sent = true
                        active = systemInstallQueue.removeFirst()
                        queueWatchers.remove(file)?.cancel()
                        publishHead()
                    }
                    true
                } finally {
                    if (!sent) {
                        trip?.ended()
                        discardAttempt(head)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            synchronized(this@ExtensionInstallCoordinator) {
                if (systemInstallQueue.firstOrNull() === head) {
                    systemInstallQueue.removeFirst()
                    queueWatchers.remove(file)?.cancel()
                    release(head, failure.takeIf { head.selection.isCurrent() })
                    publishHead()
                }
            }
            return false
        }
    }

    fun proceed() = synchronized(this@ExtensionInstallCoordinator) {
        _nextName.value = null
        publishHead()
    }

    fun cancelRemaining() = synchronized(this@ExtensionInstallCoordinator) { discardQueued { true } }

    fun onSystemInstallResult(installed: Boolean) {
        val finished = synchronized(this@ExtensionInstallCoordinator) {
            val apk = active ?: return
            active = null
            offerTrip?.ended()
            // Android has read the file. Keep ownership of a successful result until
            // recording and approval finish, including the wait for the repository lock.
            if (installed) apk.file.delete() else release(apk)
            _nextName.value = systemInstallQueue.firstOrNull()?.entry?.name
            publishHead()
            apk
        }
        scope.launch {
            // A handoff grants Android read access only. A cancelled or unconfirmed install
            // must never authorize another package, including one later installed privately.
            if (!installed) discardAttempt(finished)
            if (installed) {
                try {
                    sourceLock.withLock {
                        val copy = systemCopy(finished.entry.pkg)
                        if (copy?.versionCode == finished.entry.versionCode.toLong() &&
                            copy.currentSigner == finished.signer &&
                            finished.selection.isCurrent()
                        ) {
                            if (!trusted(finished.repo.indexUrl, finished.signer) && finished.selection.isCurrent()) {
                                approve(finished.repo.indexUrl, finished.signer)
                            }
                            // Consume the durable attempt last. If the process dies during
                            // the grant, recovery can verify the installed copy again.
                            optional { finished.selection.mutation?.let { lane?.installed(it, finished) } }
                        } else {
                            discardAttempt(finished)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Log.w(TAG, "Could not record installation confirmation (${error.javaClass.simpleName})")
                } finally {
                    finish(finished.entry.pkg, finished.selection.owner)
                }
            }
            onSystemInstallFinished()
        }
    }

    companion object {
        /**
         * What went wrong in the reader's terms, and whether the Android installer
         * can be offered instead. Never attach the throwable. Its message or cause may contain a private URL.
         */
        internal fun mapInstallError(context: Context, error: Throwable): Pair<String, Boolean> {
            Log.w(TAG, "Extension install failed (${error.javaClass.simpleName})")
            val (message, canFallback) = installErrorMessageRes(error)
            return context.getString(message) to canFallback
        }

        internal fun installErrorMessageRes(error: Throwable): Pair<Int, Boolean> = when (error) {
            is HashMismatchException -> R.string.extension_problem_damaged to false
            is ApkTooLargeException -> R.string.extension_install_error_too_large to false
            is GitHubRateLimitException -> R.string.extensions_rate_limit_title to false
            is ExtensionInstallException -> when (error.reason) {
                ExtensionInstallFailureReason.HASH_MISMATCH,
                ExtensionInstallFailureReason.CORRUPT_APK -> R.string.extension_problem_damaged to false

                ExtensionInstallFailureReason.PACKAGE_MISMATCH,
                ExtensionInstallFailureReason.INDEX_MISMATCH,
                ExtensionInstallFailureReason.NOT_AN_EXTENSION,
                ExtensionInstallFailureReason.NO_CODE -> R.string.extension_problem_listing to false

                ExtensionInstallFailureReason.MISSING_SHA256 -> R.string.extension_problem_listing to true
                ExtensionInstallFailureReason.UNSIGNED -> R.string.extension_problem_listing to false

                ExtensionInstallFailureReason.NATIVE_LIBS_NOT_ALLOWED ->
                    R.string.extension_problem_android_only to true

                ExtensionInstallFailureReason.API_INCOMPATIBLE -> R.string.extension_problem_update_app to false

                ExtensionInstallFailureReason.SIGNER_MISMATCH -> R.string.extension_problem_tampered to false

                // Handled by the trust dialog before errors are mapped.
                ExtensionInstallFailureReason.TOFU_REQUIRED -> R.string.error_download_failed to false

                ExtensionInstallFailureReason.DOWNGRADE -> R.string.extension_install_error_downgrade to false
                ExtensionInstallFailureReason.ALREADY_INSTALLED ->
                    R.string.extension_install_error_already_installed to false
                ExtensionInstallFailureReason.FILE_TOO_LARGE -> R.string.extension_install_error_too_large to false
                ExtensionInstallFailureReason.COMMIT_FAILED ->
                    R.string.extension_install_error_commit_failed to false
            }
            else -> R.string.error_download_failed to false
        }
    }
}
