package io.grimoire.reading.sync

/** End an attempt in the same transaction as its queue, answers and retry deadline. */
suspend fun SyncTransaction.resetExtensionLane() {
    val current = state() ?: return
    resetExtensionLane(current)
}

internal suspend fun SyncTransaction.resetExtensionLane(current: SyncState): SyncState {
    dropExtensionEdits()
    val cleared = current.copy(
        extensionsActive = false, extensionsSeeded = false, extensionsSeedInFlight = false, extensionsSeedSuppressed = false,
    )
    saveState(cleared)
    return cleared
}

/** Replace revokes even an unanswered automatic upload. Never reuse its token for a subset.
 * Keep reader edits from mixed requests with their exact stamps. A reader-only request stays frozen.
 */
internal suspend fun SyncTransaction.discardAutomaticUploads(): List<QueuedEdit> {
    val waiting = unansweredExtensions()
    val mixedOrAutomatic = waiting.any { it.edit.isAutomaticExtensionWrite }
    if (mixedOrAutomatic) {
        for (entry in waiting) replace(entry.copy(batch = null))
        val attempt = extensionAttempt()
        saveExtensionAttempt(if (attempt.retryAfterSeconds > 0L) {
            attempt.copy(frozenCursor = null, splitThrough = 0, batchLimit = SyncEngine.MAX_BATCH)
        } else ExtensionAttempt())
    }
    dropExtensionEdits(automaticOnly = true)
    return if (mixedOrAutomatic) emptyList() else waiting
}

internal val RecordRef.isExtension get() = kind == RecordKind.REPO || kind == RecordKind.SOURCE

internal val SyncRecord.isLiveExtension: Boolean
    get() = this is SyncRecord.Repo && added || this is SyncRecord.Source && installed

/** Both a stripped inactive record and a legacy tombstone prevent automatic re-enrollment. */
internal suspend fun SyncTransaction.extensionWasRemoved(target: RecordRef): Boolean =
    when (val record = stored(target)?.record) {
        is SyncRecord.Repo -> !record.added
        is SyncRecord.Source -> !record.installed
        is SyncRecord.Deleted -> true
        else -> false
    }

/** Each surviving field keeps its original carrier, stamp and write mode. Frozen entries never change. */
internal suspend fun SyncTransaction.coalesceExtensionOutbox(edit: SyncEdit): SyncEdit? {
    val existing = queuedFor(edit.target, 0)
    if (edit.isAutomaticExtensionWrite) {
        if (existing.any { !it.edit.isAutomaticExtensionWrite || it.edit == edit }) return null
        if (hasExtensionLimit(edit.target) || extensionWasRemoved(edit.target)) return null
    } else {
        clearExtensionAnswers(edit.target)
        val attempt = extensionAttempt()
        if (attempt.retryAtMillis != 0L && attempt.retryAfterSeconds == 0L) {
            saveExtensionAttempt(attempt.copy(failure = null, retryAtMillis = 0))
        }
    }
    val unsent = existing.filter { it.batch == null }
    if (edit is SyncEdit.PutSource || edit is SyncEdit.PutRepo && edit.added == false) {
        dequeueExtensions(unsent.map { it.position })
        return edit
    }
    if (edit !is SyncEdit.PutRepo) return edit
    for (entry in unsent) {
        val older = entry.edit as SyncEdit.PutRepo
        if (entry.rejection != null) {
            dequeueExtensions(listOf(entry.position))
            continue
        }
        if (older.added == false) continue
        val retained = older.copy(
            android = older.android.takeIf { edit.android == null },
            desktop = older.desktop.takeIf { edit.desktop == null },
            name = older.name.takeIf { edit.name == null },
        )
        if (retained.android != null || retained.desktop != null) {
            if (retained != older) replace(entry.copy(edit = retained))
        } else if (retained.name == null || older.onlyIfMissing) {
            // M13 forbids a name alone. Keep a reader name on its original write. An obsolete
            // automatic slot must not win a fill race or turn its optional label into a rename.
            dequeueExtensions(listOf(entry.position))
        }
    }
    return edit
}

internal fun SyncEdit.slots(): List<String> = when (this) {
    is SyncEdit.PutRepo -> buildList {
        if (android != null) add(ExtensionPlatform.ANDROID.name)
        if (desktop != null) add(ExtensionPlatform.DESKTOP.name)
    }
    is SyncEdit.PutSource -> listOf("SOURCE")
    else -> emptyList()
}

/**
 * True when at least one extension edit in the outbox can actually be sent now (either an
 * unanswered in-flight push, a repo edit, an official/uninstall source edit, or a custom-repo
 * install whose parent repository is already live in `sync_repos`). Blocked child installs
 * behind an absent/removed parent repository return false.
 */
suspend fun SyncTransaction.hasActionableExtensionEdits(now: Long = System.currentTimeMillis()): Boolean =
    hasExtensionWork(now, includeClockPause = false)

internal suspend fun SyncTransaction.hasExtensionWork(now: Long, includeClockPause: Boolean): Boolean {
    val current = state() ?: return false
    if (!current.features.extensions || currentAttempt(now).retryAtMillis > now) return false
    val frozen = unansweredExtensions()
    if (frozen.isNotEmpty()) return true
    val pause = current.serverTime?.plus(Hlc.MAX_AHEAD_MILLIS)
    if (!includeClockPause && pause != null && (current.extensionsAccepted?.wallMillis ?: 0) > pause) return false
    var after = 0L
    while (true) {
        val page = queuedExtensions(after, 200)
        if (page.isEmpty()) return false
        for (entry in page) {
            if (entry.rejection != null || entry.batch != null || current.extensionsSeedSuppressed && entry.edit.isAutomaticExtensionWrite) continue
            val clean = validateAndNormalizeExtensionEdit(entry.edit) ?: continue
            if (clean is SyncEdit.PutSource && clean.installed) {
                val parentId = clean.repoId
                if (parentId != null && SyncRepoUrls.isValidRepoId(parentId) &&
                    (stored(RecordRef(RecordKind.REPO, parentId))?.record as? SyncRecord.Repo)?.added != true
                ) continue
            }
            return true
        }
        after = page.last().position
    }
}

/**
 * Pre-validates and queues adding or updating a custom extension repository.
 * Returns null without queueing if sync is not set up, [indexUrl] is official or local-only,
 * or [platform] is [ExtensionPlatform.DESKTOP] with a non-null invalid [publicKey].
 */
suspend fun SyncTransaction.queueRepoAdd(
    indexUrl: String,
    platform: ExtensionPlatform,
    name: String? = null,
    publicKey: String? = null,
    onlyIfMissing: Boolean = false,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? {
    val parsed = SyncRepoUrls.classify(indexUrl) as? SyncRepoUrl.Eligible ?: return null
    val edit = when (platform) {
        ExtensionPlatform.ANDROID -> SyncEdit.PutRepo(
            repoId = parsed.repoId,
            added = true,
            name = SyncLimits.repoName(name),
            android = AndroidRepoTarget(parsed.normalizedUrl),
            onlyIfMissing = onlyIfMissing,
        )
        ExtensionPlatform.DESKTOP -> {
            if (publicKey != null && !SyncRepoUrls.isValidDesktopPublicKey(publicKey)) return null
            SyncEdit.PutRepo(
                repoId = parsed.repoId,
                added = true,
                name = SyncLimits.repoName(name),
                desktop = DesktopRepoTarget(parsed.normalizedUrl, publicKey),
                onlyIfMissing = onlyIfMissing,
            )
        }
    }
    return queue(edit, clock, anchor)
}

/**
 * Pre-validates and queues removing a custom extension repository by its raw [indexUrl].
 * Returns null without queueing for official or local-only addresses, or when sync is not set up.
 */
suspend fun SyncTransaction.queueRepoRemove(
    indexUrl: String,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? {
    val parsed = SyncRepoUrls.classify(indexUrl) as? SyncRepoUrl.Eligible ?: return null
    return queueRepoRemoveById(parsed.repoId, clock, anchor)
}

/** Queues removing a custom extension repository by validated [repoId] (`rep_...`). */
suspend fun SyncTransaction.queueRepoRemoveById(
    repoId: String,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? {
    if (!SyncRepoUrls.isValidRepoId(repoId)) return null
    return queue(SyncEdit.PutRepo(repoId = repoId, added = false, onlyIfMissing = false), clock, anchor)
}

/**
 * Pre-validates and queues installing an extension owned by [repoIndexUrl] (official or eligible custom).
 * Invalid optional [name] or [lang] is omitted rather than blocking the install.
 * Returns null without queueing if [packageName] is invalid or [repoIndexUrl] is local-only.
 */
suspend fun SyncTransaction.queueSourceInstall(
    packageName: String,
    repoIndexUrl: String?,
    name: String? = null,
    lang: String? = null,
    onlyIfMissing: Boolean = false,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? {
    val sourceId = SyncRepoUrls.sourceIdForPackage(packageName) ?: return null
    val repoId = when (val classified = SyncRepoUrls.classify(repoIndexUrl)) {
        SyncRepoUrl.Official -> SyncRepoUrls.OFFICIAL_REPO_ID
        is SyncRepoUrl.Eligible -> classified.repoId
        SyncRepoUrl.LocalOnly -> return null
    }
    return queue(
        SyncEdit.PutSource(
            sourceId = sourceId,
            packageName = packageName,
            installed = true,
            repoId = repoId,
            name = SyncLimits.text(name?.trim())?.trimEnd()?.takeIf { it.isNotEmpty() },
            lang = SyncLimits.languageTag(lang),
            onlyIfMissing = onlyIfMissing,
        ),
        clock,
        anchor,
    )
}

/** Pre-validates and queues uninstalling an extension (`installed = false`, metadata stripped). */
suspend fun SyncTransaction.queueSourceUninstall(
    packageName: String,
    clock: SyncClock = SyncClock.SYSTEM,
    anchor: MonotonicAnchor? = null,
): QueuedEdit? {
    val sourceId = SyncRepoUrls.sourceIdForPackage(packageName) ?: return null
    return queue(
        SyncEdit.PutSource(
            sourceId = sourceId,
            packageName = packageName,
            installed = false,
            onlyIfMissing = false,
        ),
        clock,
        anchor,
    )
}
