package io.grimoire.reading.sync

/**
 * A local repository row supplied to [ExtensionSyncReconciler] without rewriting stored URLs.
 * Multiple rows whose raw [indexUrl] classifies to the same canonical repository are grouped
 * in memory; the logical repository is treated as disabled only if ALL matching rows are disabled.
 */
data class ReconcilerLocalRepo(
    val indexUrl: String,
    val enabled: Boolean = true,
    val name: String? = null,
    val publicKey: String? = null,
)

/** One row in the "From your other devices" card computed by [ExtensionSyncReconciler]. */
sealed interface ExtensionOfferRow {
    /** `"official"` or `"rep_..."`. */
    val repoId: String

    /** Offered cloud extensions belonging to this repository, in deterministic display order. */
    val extensions: List<SyncRecord.Source>

    /**
     * Direct offer(s) from a repository that is already locally added and enabled on this device.
     * - [directSingle] is true when exactly one extension is offered for this repository, allowing
     *   the card to show **Install** and **Not on this device** directly without an extra sheet.
     * - When [isOfficial] is true, callers MUST use their built-in official repository URL and
     *   built-in signing pin rather than any local alias URL.
     */
    data class Direct(
        override val repoId: String,
        val isOfficial: Boolean,
        val displayName: String?,
        val targetUrl: String?,
        val desktopPublicKey: String?,
        override val extensions: List<SyncRecord.Source>,
        val directSingle: Boolean,
    ) : ExtensionOfferRow

    /**
     * One un-enrolled live custom cloud repository shown as a **Review** row counting its linked
     * live cloud extensions, with ZERO network fetches and NO compatibility claims until tapped.
     * - [targetUrl] is the exact canonical URL to freeze before the first network request.
     * - [displayAddress] is the folder URL for exact lowercase `index.json`/`jar-index.json`,
     *   or the full canonical URL otherwise.
     * - [probingSibling] is true on Desktop when [targetUrl] is derived from `android.indexUrl`
     *   ending in exact lowercase `/index.json` (no `desktop` slot on the cloud repo yet).
     */
    data class Review(
        override val repoId: String,
        val displayName: String?,
        val targetUrl: String,
        val displayAddress: String,
        val desktopPublicKey: String?,
        val probingSibling: Boolean,
        override val extensions: List<SyncRecord.Source>,
        /** Resolve conflicting local enrollments or pins before any request, even after Review is tapped. */
        val requiresTrustResolution: Boolean = false,
    ) : ExtensionOfferRow
}

/** Deterministic output of [ExtensionSyncReconciler.plan]. */
data class ExtensionOfferPlan(
    /** Rows for "From your other devices" (Official first if present, then custom repos by name/id). */
    val rows: List<ExtensionOfferRow> = emptyList(),
    /** Live custom cloud repositories with no usable target on this platform (or Desktop sibling-404). */
    val unavailableRepos: List<SyncRecord.Repo> = emptyList(),
    /** Offered cloud extensions known unavailable on this platform (either via unavailable repo or local catalog filter). */
    val unavailableExtensions: List<SyncRecord.Source> = emptyList(),
) {
    val isEmpty: Boolean get() = rows.isEmpty()

    /**
     * Whether to show the muted "No Desktop version" / unavailable note at the bottom of the card.
     * Disappears completely when nothing else is offered (never keeps an empty card visible).
     */
    val showUnavailableNote: Boolean
        get() = (unavailableRepos.isNotEmpty() || unavailableExtensions.isNotEmpty()) && rows.isNotEmpty()
}

/**
 * Pure, zero-I/O two-stage offer planner shared by Android and Desktop (Sections 1, 5.6, 6, 7).
 *
 * Enforces:
 * - Local extension switch OFF or hidden content locked (hidden category OR hidden PIN, fail closed) -> empty plan.
 * - Two-stage offers: un-enrolled live custom cloud repos produce one [ExtensionOfferRow.Review] row
 *   counting linked live cloud extensions without fetching or making compatibility claims; direct
 *   offers ([ExtensionOfferRow.Direct]) require a locally added, enabled repository with matching
 *   canonical address.
 * - Never offers extensions whose parent cloud repo is missing or removed (`added = false`).
 * - Official wins over foreign for new offers; removing or disabling the official repo locally
 *   suppresses all `"official"` offers.
 * - Multiple local spellings of the same canonical repo collapse in memory without mutating stored
 *   URLs; the repo is treated as disabled only if ALL matching rows are disabled.
 * - User dismissals ([dismissedRepoIds], [dismissedSourceIds]) stay strictly separate from Desktop's
 *   sibling-404 probe cache ([sibling404RepoIds]), which stops suppressing once `repo.desktop != null` arrives.
 * - Android v1 offers un-enrolled custom repos only when `repo.android != null` (no Android sibling probe).
 * - Desktop offers `repo.desktop != null`, or derived `jar-index.json` when `repo.android` ends in
 *   exact lowercase `/index.json` and is not in [sibling404RepoIds].
 */
object ExtensionSyncReconciler {
    private class LocalCustomRow(
        val normalizedUrl: String,
        val enabled: Boolean,
        val name: String?,
        val publicKey: String?,
    )

    fun plan(
        platform: ExtensionPlatform,
        extensionsEnabled: Boolean,
        hiddenLocked: Boolean,
        cloudRepos: List<SyncRecord.Repo>,
        cloudSources: List<SyncRecord.Source>,
        localRepos: List<ReconcilerLocalRepo>,
        localInstalledPackages: Set<String>,
        dismissedRepoIds: Set<String> = emptySet(),
        dismissedSourceIds: Set<String> = emptySet(),
        sibling404RepoIds: Set<String> = emptySet(),
        /**
         * Optional map from enrolled `repoId` (`"official"` or `"rep_..."`) to the set of compatible
         * `packageName`s currently published in that repository's loaded local catalog.
         * - When `"official"` is present and the official repository is enabled locally, a cloud
         *   extension from a foreign custom repository whose package is in the official catalog is
         *   offered under the Official row instead of the foreign one (official before foreign).
         * - When present for an already-enrolled enabled repo, cloud extensions absent from the set
         *   are classified as unavailable on this platform rather than offered.
         */
        availablePackagesByRepoId: Map<String, Set<String>> = emptyMap(),
    ): ExtensionOfferPlan {
        if (!extensionsEnabled || hiddenLocked) return ExtensionOfferPlan()

        // Group local repositories in memory by canonical classification without mutating stored URLs,
        // retaining each row's exact canonical target URL and pinned Desktop public key.
        var officialEnabled = false
        val localCustomRows = HashMap<String, MutableList<LocalCustomRow>>()
        for (repo in localRepos) {
            when (val classified = SyncRepoUrls.classify(repo.indexUrl)) {
                SyncRepoUrl.Official -> {
                    if (repo.enabled) officialEnabled = true
                }
                is SyncRepoUrl.Eligible -> {
                    localCustomRows.getOrPut(classified.repoId) { ArrayList() } += LocalCustomRow(
                        normalizedUrl = classified.normalizedUrl,
                        enabled = repo.enabled,
                        name = repo.name?.trim()?.takeIf { it.isNotEmpty() },
                        publicKey = repo.publicKey,
                    )
                }
                SyncRepoUrl.LocalOnly -> Unit
            }
        }

        val liveCloudRepos = cloudRepos.filter { it.added }.associateBy { it.repoId }
        val officialCatalog = availablePackagesByRepoId[SyncRepoUrls.OFFICIAL_REPO_ID]

        // Collect live, non-installed, non-dismissed cloud sources whose parent is eligible/live.
        // Official before foreign: when the built-in official repository is enabled locally and its
        // catalog contains the same package, offer it under Official rather than the foreign repo
        // (without mutating the cloud record or any already-installed extension's origin).
        val officialCandidates = ArrayList<SyncRecord.Source>()
        val customCandidates = ArrayList<SyncRecord.Source>()
        for (source in cloudSources) {
            if (!source.installed) continue
            if (source.sourceId in dismissedSourceIds) continue
            if (source.packageName in localInstalledPackages) continue
            val parentId = source.repoId ?: continue
            if (parentId == SyncRepoUrls.OFFICIAL_REPO_ID) {
                if (officialEnabled) officialCandidates += source
            } else if (parentId in liveCloudRepos) {
                if (officialEnabled && officialCatalog != null && source.packageName in officialCatalog) {
                    officialCandidates += source
                } else {
                    customCandidates += source
                }
            }
        }

        // Official wins over foreign if duplicates ever appear.
        val officialPackages = officialCandidates.mapTo(HashSet()) { it.packageName }
        val sourcesByRepo = HashMap<String, MutableList<SyncRecord.Source>>()
        val seenOfficialPkg = HashSet<String>()
        for (source in officialCandidates) {
            if (seenOfficialPkg.add(source.packageName)) {
                sourcesByRepo.getOrPut(SyncRepoUrls.OFFICIAL_REPO_ID) { ArrayList() } += source
            }
        }
        for (source in customCandidates) {
            if (source.packageName in officialPackages) continue
            val parentId = checkNotNull(source.repoId)
            sourcesByRepo.getOrPut(parentId) { ArrayList() } += source
        }

        val rows = ArrayList<ExtensionOfferRow>()
        val unavailableRepos = ArrayList<SyncRecord.Repo>()
        val unavailableExtensions = ArrayList<SyncRecord.Source>()

        // 1. Official row (always first if enabled and has offerable extensions).
        val rawOfficial = sourcesByRepo[SyncRepoUrls.OFFICIAL_REPO_ID].orEmpty().sortedWith(SOURCE_ORDER)
        if (officialEnabled && rawOfficial.isNotEmpty()) {
            val offerable = if (officialCatalog == null) rawOfficial else rawOfficial.filter { it.packageName in officialCatalog }
            if (officialCatalog != null) {
                rawOfficial.filterTo(unavailableExtensions) { it.packageName !in officialCatalog }
            }
            if (offerable.isNotEmpty()) {
                rows += ExtensionOfferRow.Direct(
                    repoId = SyncRepoUrls.OFFICIAL_REPO_ID,
                    isOfficial = true,
                    displayName = null,
                    targetUrl = null,
                    desktopPublicKey = null,
                    extensions = offerable,
                    directSingle = offerable.size == 1,
                )
            }
        }

        // 2. Live custom cloud repositories in deterministic order.
        val sortedRepos = liveCloudRepos.values.sortedWith(REPO_ORDER)
        for (repo in sortedRepos) {
            val rawExts = sourcesByRepo[repo.repoId].orEmpty().sortedWith(SOURCE_ORDER)
            val localRows = localCustomRows[repo.repoId]
            if (localRows != null) {
                val enabledLocals = localRows.filter { it.enabled }
                // Locally added custom repo: disabled locally suppresses all offers without removing from cloud.
                if (enabledLocals.isEmpty()) continue
                val cloudSlotUrl = when (platform) {
                    ExtensionPlatform.ANDROID -> repo.android?.indexUrl
                    ExtensionPlatform.DESKTOP -> repo.desktop?.indexUrl
                }
                // Trust belongs to the exact local address. A cloud key or row order must never
                // resolve a disagreement between aliases, including a disabled alias with a pin.
                val localTargets = enabledLocals.map { it.normalizedUrl }.distinct().sorted()
                val suffix = if (platform == ExtensionPlatform.DESKTOP) "/jar-index.json" else "/index.json"
                val target = if (cloudSlotUrl != null) {
                    val slot = SyncRepoUrls.classify(cloudSlotUrl) as? SyncRepoUrl.Eligible
                    if (slot == null || slot.repoId != repo.repoId) {
                        unavailableRepos += repo
                        unavailableExtensions += rawExts
                        continue
                    }
                    slot.normalizedUrl
                } else localTargets.firstOrNull { it.endsWith(suffix) } ?: localTargets.first()
                val pins = localRows.filter { it.normalizedUrl == target }.map { it.publicKey }.distinct()
                val ambiguous = (cloudSlotUrl == null && localTargets.size > 1) ||
                    (platform == ExtensionPlatform.DESKTOP && conflictingDesktopKeys(pins))
                val matchedLocal = enabledLocals.firstOrNull {
                    !ambiguous && it.normalizedUrl == target && (platform != ExtensionPlatform.DESKTOP ||
                        cloudSlotUrl == null || it.publicKey == repo.desktop?.publicKey)
                }
                if (matchedLocal != null) {
                    if (rawExts.isEmpty()) continue
                    val catalog = availablePackagesByRepoId[repo.repoId]
                    val offerable = if (catalog == null) rawExts else rawExts.filter { it.packageName in catalog }
                    if (catalog != null) {
                        rawExts.filterTo(unavailableExtensions) { it.packageName !in catalog }
                    }
                    if (offerable.isNotEmpty()) {
                        val displayName = matchedLocal.name
                            ?: enabledLocals.firstNotNullOfOrNull { it.name }
                            ?: repo.name
                        rows += ExtensionOfferRow.Direct(
                            repoId = repo.repoId,
                            isOfficial = false,
                            displayName = displayName,
                            targetUrl = matchedLocal.normalizedUrl,
                            desktopPublicKey = if (platform == ExtensionPlatform.DESKTOP) matchedLocal.publicKey else null,
                            extensions = offerable,
                            directSingle = offerable.size == 1,
                        )
                    }
                    continue
                }
                // Local repo shares folder repoId but cloud names a DIFFERENT target URL or Desktop signing key:
                // require explicit Review rather than silently switching target/key in a Direct offer.
                if (repo.repoId in dismissedRepoIds) continue
                val reviewTarget = if (ambiguous && cloudSlotUrl == null) {
                    val localKey = pins.filterNotNull().singleOrNull()?.takeIf(SyncRepoUrls::isValidDesktopPublicKey)
                    ReviewTarget(target, localKey.takeIf { platform == ExtensionPlatform.DESKTOP }, probingSibling = false)
                } else resolveReviewTarget(platform, repo, sibling404RepoIds)
                if (reviewTarget == null) {
                    unavailableRepos += repo
                    unavailableExtensions += rawExts
                    continue
                }
                rows += ExtensionOfferRow.Review(
                    repoId = repo.repoId,
                    displayName = repo.name,
                    targetUrl = reviewTarget.url,
                    displayAddress = SyncRepoUrls.displayAddress(reviewTarget.url),
                    desktopPublicKey = reviewTarget.publicKey,
                    probingSibling = reviewTarget.probingSibling,
                    extensions = rawExts,
                    requiresTrustResolution = ambiguous || (platform == ExtensionPlatform.DESKTOP &&
                        pins.any { it != null && it != reviewTarget.publicKey }),
                )
                continue
            }

            // Un-enrolled live custom cloud repository: check user dismissal first.
            if (repo.repoId in dismissedRepoIds) continue

            // Check platform target availability (zero network requests; Desktop sibling-404 clears when desktop arrives).
            val target = resolveReviewTarget(platform, repo, sibling404RepoIds)
            if (target == null) {
                unavailableRepos += repo
                unavailableExtensions += rawExts
                continue
            }
            rows += ExtensionOfferRow.Review(
                repoId = repo.repoId,
                displayName = repo.name,
                targetUrl = target.url,
                displayAddress = SyncRepoUrls.displayAddress(target.url),
                desktopPublicKey = target.publicKey,
                probingSibling = target.probingSibling,
                extensions = rawExts,
            )
        }

        return ExtensionOfferPlan(
            rows = rows,
            unavailableRepos = unavailableRepos,
            unavailableExtensions = unavailableExtensions,
        )
    }

    private class ReviewTarget(
        val url: String,
        val publicKey: String?,
        val probingSibling: Boolean,
    )

    private fun resolveReviewTarget(
        platform: ExtensionPlatform,
        repo: SyncRecord.Repo,
        sibling404RepoIds: Set<String>,
    ): ReviewTarget? {
        return when (platform) {
            ExtensionPlatform.ANDROID -> {
                // Android v1 offers un-enrolled custom repos only when repo.android is present (no sibling probe).
                val url = repo.android?.indexUrl ?: return null
                val parsed = SyncRepoUrls.classify(url) as? SyncRepoUrl.Eligible ?: return null
                if (parsed.repoId != repo.repoId) return null
                ReviewTarget(parsed.normalizedUrl, publicKey = null, probingSibling = false)
            }
            ExtensionPlatform.DESKTOP -> {
                val desktop = repo.desktop
                if (desktop != null) {
                    // Direct desktop slot: sibling-404 cache NEVER suppresses once repo.desktop arrives!
                    val parsed = SyncRepoUrls.classify(desktop.indexUrl) as? SyncRepoUrl.Eligible ?: return null
                    if (parsed.repoId != repo.repoId) return null
                    if (desktop.publicKey != null && !SyncRepoUrls.isValidDesktopPublicKey(desktop.publicKey)) return null
                    ReviewTarget(parsed.normalizedUrl, publicKey = desktop.publicKey, probingSibling = false)
                } else {
                    val androidUrl = repo.android?.indexUrl ?: return null
                    if (repo.repoId in sibling404RepoIds) return null
                    val sibling = SyncRepoUrls.siblingJarIndexUrl(androidUrl) ?: return null
                    if ((SyncRepoUrls.classify(sibling) as? SyncRepoUrl.Eligible)?.repoId != repo.repoId) return null
                    ReviewTarget(sibling, publicKey = null, probingSibling = true)
                }
            }
        }
    }

    private val SOURCE_ORDER = compareBy<SyncRecord.Source>(
        { (it.name ?: it.packageName).lowercase() },
        { it.packageName },
        { it.sourceId },
    )

    private val REPO_ORDER = compareBy<SyncRecord.Repo>(
        { (it.name ?: it.repoId).lowercase() },
        { it.repoId },
    )
}

/** Include disabled, unsigned and malformed aliases when deciding whether trust is unambiguous. */
internal fun conflictingDesktopKeys(keys: List<String?>): Boolean =
    keys.distinct().size > 1 || keys.any { it != null && !SyncRepoUrls.isValidDesktopPublicKey(it) }
