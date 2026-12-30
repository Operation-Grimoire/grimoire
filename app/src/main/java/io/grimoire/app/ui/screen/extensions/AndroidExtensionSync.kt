package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.AppPreferences
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.data.sync.AndroidExtensionLane
import io.grimoire.app.data.sync.ExtensionOwner
import io.grimoire.app.data.sync.ExtensionSessionState
import io.grimoire.app.extension.ExtensionInstallCoordinator
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.InstallGuard
import io.grimoire.app.extension.repo.ExtensionIndexFetcher
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.extension.repo.localAddresses
import io.grimoire.reading.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val OFFICIAL = ExtensionRepository.DEFAULT_REPO_INDEX_URL
private val ANDROID = ExtensionPlatform.ANDROID

/** The cloud parent and the enrolled row are independent. In particular a source offered
 * by Official may still have a different live parent in the account. */
internal data class OfferBinding(
    val owner: ExtensionOwner,
    val row: ExtensionOfferRow,
    val local: RepoEntity?,
    val parents: Map<String, String?>,
    val revision: Long,
) {
    fun current(session: ExtensionSessionState?): Boolean {
        if (session?.owner !== owner || !session.choices.enabled) return false
        val cloud = session.cloud
        // Acknowledging the first member can update its cloud label and sequence during a batch.
        // Never accept a changed parent, package or removal in place of the approved source.
        return row.extensions.all { original ->
            cloud.sources.any { source ->
                source.installed && source.sourceId == original.sourceId && source.packageName == original.packageName &&
                    source.repoId == original.repoId
            }
        } && parents.all { (id, address) ->
            cloud.repos.any { it.repoId == id && it.added && it.android?.indexUrl == address }
        }
    }
}

private fun RemoteExtension.offered(): OfferedExtension? {
    if (url.toHttpUrlOrNull() == null || !SyncRepoUrls.isValidPackageName(pkg)) return null
    val pin = signerSha256?.takeIf(String::isNotBlank)?.let {
        if (it.length != 64 || !it.all { ch -> ch in "0123456789abcdefABCDEF" }) return null
        OfferKey.fromBytes(it.hexToByteArray())
    }
    return OfferedExtension(pkg, name, lang, versionName, pin, this)
}

private fun List<RemoteExtension>.compatible() =
    mapNotNull { it.offered() }.groupBy { it.pkg }.mapNotNull { (_, items) -> items.singleOrNull() }.associateBy { it.pkg }

/** Pure projection over catalogs that have already been loaded by the ordinary Extensions list. */
internal fun projectOffers(
    session: ExtensionSessionState,
    repos: List<RepoEntity>,
    installed: Set<String>,
    access: OfferAccess?,
    revisions: Map<String, Long>,
    cached: (String) -> List<RemoteExtension>?,
): ExtensionSyncState {
    val (owner, choices, cloud) = session
    val refused = cloud.limits.map { it.target.id }.toSet()
    val result = ExtensionSyncState(
        owner.account, choices,
        localOnlyUrls = repos.filter { localAddresses.identity(it.indexUrl) == null }.mapTo(hashSetOf()) { it.indexUrl },
        excessUrls = repos.filter { localAddresses.identity(it.indexUrl) in refused }.mapTo(hashSetOf()) { it.indexUrl },
        extensionLimit = cloud.limits.any { it.kind == ExtensionLimitRefusal.Kind.SOURCES },
    )
    if (!choices.enabled || access?.allows(owner.account) != true) return result
    val enabled = repos.filter { it.enabled }
    val catalogs = enabled.mapNotNull { repo ->
        val target = localAddresses.target(repo.indexUrl) ?: return@mapNotNull null
        val entries = cached(repo.indexUrl) ?: return@mapNotNull null
        target to entries.compatible()
    }.toMap()
    // Wait for an enabled official catalog before deciding whether a foreign source belongs there.
    if (enabled.any { localAddresses.target(it.indexUrl) == OFFICIAL } && OFFICIAL !in catalogs) return result
    val available = catalogs.entries.groupBy { localAddresses.identity(it.key)!! }
        .mapValues { (_, lists) -> lists.flatMapTo(hashSetOf()) { it.value.keys } }
    fun planned(without: Set<String>) = ExtensionSyncReconciler.plan(
        ANDROID, choices.enabled, hiddenLocked = false, cloud.repos, cloud.sources,
        repos.map { ReconcilerLocalRepo(it.indexUrl, it.enabled, it.name) }, installed,
        dismissedRepoIds = without, dismissedSourceIds = without,
        availablePackagesByRepoId = available,
    )
    fun offer(row: ExtensionOfferRow): RepoOffer? {
        val direct = row as? ExtensionOfferRow.Direct
        val review = row as? ExtensionOfferRow.Review
        val official = direct?.isOfficial == true
        val url = if (official) OFFICIAL else direct?.targetUrl ?: review?.targetUrl ?: return null
        val local = if (direct != null) enabled.firstOrNull { localAddresses.target(it.indexUrl) == url } else null
        val usable = url.toHttpUrlOrNull()?.toString() == url && review?.requiresTrustResolution != true &&
            (review == null || !localAddresses.duplicate(repos, url))
        val endpoint = if (official) OfferEndpoint.Official else OfferEndpoint.Custom(
            url, SyncRepoUrls.safeHostForLog(url), usable = usable,
        )
        val entries = if (direct != null) {
            val listing = catalogs[url] ?: return null
            row.extensions.map { source -> listing[source.packageName] ?: return null }
        } else row.extensions.map { OfferedExtension(it.packageName, it.displayLabel(), it.lang.orEmpty()) }
        val parentIds = row.extensions.mapNotNull { it.repoId }.toSet() + row.repoId
        val parents = cloud.repos.filter { it.repoId in parentIds }.associate { it.repoId to it.android?.indexUrl }
        val revision = revisions[url] ?: 0L
        val binding = OfferBinding(owner, row, local, parents, revision)
        val id = bindingToken(listOf(row.repoId, url, local?.id?.toString(), revision.toString()) +
            row.extensions.map { it.seq.toString() }, entries)
        return RepoOffer(id, row.displayLabel(ExtensionRepository.DEFAULT_REPO_NAME), entries, endpoint,
            localUrl = local?.let { url }, localEnabled = local != null, binding = binding)
    }
    // One by one, as "Show again" works: listed only if that alone brings an offer on the screen.
    val dismissed = choices.turnedDown.mapNotNull { token ->
        val row = planned(choices.dismissed - token).rows.firstOrNull { row ->
            (row is ExtensionOfferRow.Review && row.repoId == token) || row.extensions.any { it.sourceId == token }
        } ?: return@mapNotNull null
        if (offer(row)?.shows != true) return@mapNotNull null
        val source = row.extensions.find { it.sourceId == token }
        when {
            source != null -> DismissedOffer(
                token, source.displayLabel(), row.displayLabel(ExtensionRepository.DEFAULT_REPO_NAME), source.lang.orEmpty(), owner,
            )
            // Its extensions come back with it.
            row is ExtensionOfferRow.Review ->
                DismissedOffer(token, row.displayLabel(), SyncRepoUrls.safeHostForLog(row.targetUrl), owner = owner)
            else -> null
        }
    }.sortedWith(compareBy({ it.from }, { it.name }, { it.token }))
    return result.copy(dismissed = dismissed, offers = planned(choices.dismissed).rows.mapNotNull(::offer))
}

/** Constructed on the first enabled session, never just for the account switch. */
internal class ExtensionOfferInputs @Inject constructor(
    val repos: ExtensionRepository,
    val manager: ExtensionManager,
    val indexes: ExtensionIndexFetcher,
    val installs: ExtensionInstallCoordinator,
    val accountAccess: ExtensionOfferAccess,
    preferences: AppPreferences,
) {
    private val mode = preferences.extensionInstaller.changes()

    fun installed() = manager.installedExtensions.value.mapTo(hashSetOf()) { it.info.packageName }

    fun observe(session: ExtensionSessionState) = combine(
        repos.reposFlow, accountAccess.state, indexes.changes, manager.installedExtensions, mode,
    ) { rows, access, revisions, _, installer ->
        manager.awaitReady()
        projectOffers(session, rows, installed(), access, revisions, indexes::loadCached)
            .copy(systemInstaller = installer == ExtensionInstallerMode.SYSTEM)
    }
}

/** Account and consent are already in memory. Drop every catalog, account and
 * installer preference subscription as soon as the owner goes away or switches off. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<ExtensionSessionState?>.observeExtensionOffers(
    active: (ExtensionSessionState) -> Flow<ExtensionSyncState>,
): Flow<ExtensionSyncState?> = flatMapLatest { session ->
    when {
        session == null -> flowOf(null)
        !session.choices.enabled -> flowOf(ExtensionSyncState(session.owner.account, session.choices))
        else -> active(session)
    }
}

@Singleton
internal class AndroidExtensionSync @Inject constructor(
    private val lane: AndroidExtensionLane,
    dependencies: dagger.Lazy<ExtensionOfferInputs>,
) : ExtensionSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inputs by lazy(dependencies::get)
    private val repos get() = inputs.repos
    private val indexes get() = inputs.indexes
    private val accountAccess get() = inputs.accountAccess

    // The installer can outlive the screen. Once started, observe the in-memory
    // owner until process exit so a background result can still check its guard.
    override val state = lane.state.observeExtensionOffers { inputs.observe(it) }
        .stateIn(scope, SharingStarted.Lazily, null)

    override fun answer(enabled: Boolean) {
        val owner = lane.state.value?.owner ?: return
        if (owner.account != state.value?.account) return
        scope.launch { lane.answer(owner, enabled) }
    }

    override fun dismiss(offer: RepoOffer) {
        val binding = offer.binding ?: return
        val tokens = if (offer.newRepo) setOf(binding.row.repoId)
            else binding.row.extensions.mapTo(hashSetOf()) { it.sourceId }
        scope.launch {
            if (binding.current(lane.state.value) && accountAccess.state.value?.allows(binding.owner.account) == true) {
                lane.dismiss(binding.owner, tokens)
            }
        }
    }

    override fun restore(offer: DismissedOffer) {
        val owner = offer.owner ?: return
        scope.launch {
            if (accountAccess.state.value?.allows(owner.account) == true) lane.restore(owner, setOf(offer.token))
        }
    }

    private fun OfferRequest.checked(): OfferBinding {
        requireCurrent()
        val binding = offer.binding ?: throw ChangedOffer()
        if (!binding.current(lane.state.value) || access != accountAccess.state.value ||
            (indexes.changes.value[offer.endpoint.url] ?: 0L) != binding.revision
        ) throw ChangedOffer()
        return binding
    }

    private suspend fun OfferRequest.consent(selection: Set<String>? = null): OfferBinding {
        val binding = checked()
        val account = binding.owner.account
        val snapshot = ExtensionConsentSnapshot.capture(
            account, access.revision, HiddenAccessState.UNLOCKED, binding.row, OFFICIAL,
        ) ?: throw ChangedOffer()
        val fresh = lane.fresh(binding.owner) ?: throw ChangedOffer()
        val rows = repos.reposFlow.first()
        val current = projectOffers(fresh, rows, inputs.installed(), accountAccess.state.value, indexes.changes.value, indexes::loadCached)
            .offers.singleOrNull { it == offer }?.binding ?: throw ChangedOffer()
        checked()
        val valid = if (selection == null) snapshot.verifyFetch(
            account, access.revision, HiddenAccessState.UNLOCKED, current.row, offer.endpoint.url, OFFICIAL,
        ) else snapshot.forSelection(selection)?.verify(
            account, access.revision, HiddenAccessState.UNLOCKED, current.row, offer.endpoint.url, selection, OFFICIAL,
        ) == true
        if (!valid) throw ChangedOffer()
        return binding
    }

    override suspend fun review(request: OfferRequest): List<OfferedExtension> = withContext(Dispatchers.IO) {
        val binding = request.consent()
        if (binding.local != null) return@withContext request.offer.extensions
        // Keep a child of the owner session as well as the screen job. Either cancellation closes the socket.
        coroutineScope {
            val load = async(binding.owner.installs.job, start = CoroutineStart.LAZY) {
                indexes.fetch(request.offer.endpoint.url, cache = false) { request.checked() }.getOrThrow()
            }
            val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                merge(lane.state.map { Unit }, accountAccess.state.map { Unit }, state.map { Unit }).first {
                    runCatching { request.checked() }.isFailure
                }
                load.cancel()
            }
            try {
                val entries = load.await()
                request.checked()
                entries.compatible().values.toList()
            } finally {
                watch.cancel()
                withContext(NonCancellable) { load.cancelAndJoin() }
            }
        }
    }

    override suspend fun install(request: OfferRequest, selection: List<OfferedExtension>, review: ReviewedOffer?) = withContext(Dispatchers.IO) {
        val offer = request.offer
        val bound = request.consent(selection.mapTo(hashSetOf()) { it.pkg })
        val entries = selection.map { selected ->
            val entry = selected.remote ?: throw ChangedOffer()
            if (entry.offered() != selected) throw ChangedOffer()
            entry
        }
        val url = offer.endpoint.url
        val original = request.installGuard { bound.current(lane.state.value) }
        val caller = currentCoroutineContext().job
        // Enrollment removes the review row and cancels its screen job. Keep the local commit
        // and queue handoff together, still fenced by the caller until the DAO commits.
        withContext(NonCancellable) {
            var revision = bound.revision
            val repo = bound.local ?: run {
                val new = RepoEntity(name = offer.name, indexUrl = url)
                val catalog = review?.catalog?.map { it.remote ?: throw ChangedOffer() } ?: throw ChangedOffer()
                if (!repos.access.addIf(new) { caller.ensureActive(); request.checked(); true }) throw ChangedOffer()
                val enrolled = repos.reposFlow.first().singleOrNull { it.indexUrl == url && it.enabled }
                    ?: throw ChangedOffer()
                if (!original()) throw ChangedOffer()
                revision = indexes.rememberReviewed(url, revision, catalog) ?: throw ChangedOffer()
                repos.remerge(reloadCatalogs = true)
                enrolled
            }
            if (bound.local != null) caller.ensureActive()
            if (entries.isNotEmpty()) {
                val guard = object : InstallGuard {
                    override fun invoke() = original() && (indexes.changes.value[url] ?: 0L) == revision
                    override fun updates() = merge(original.updates(), lane.state.map { Unit }, indexes.changes.map { Unit })
                }
                if (!guard()) throw ChangedOffer()
                inputs.installs.installBatch(entries, repo, isCurrent = guard, session = bound.owner.installs)
            }
        }
    }
}
