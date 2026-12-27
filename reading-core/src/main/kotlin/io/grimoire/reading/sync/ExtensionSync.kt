package io.grimoire.reading.sync

import io.grimoire.reading.sync.SyncEngine.Companion.MAX_BATCH

/** The optional upload lane. Only the session, pull cursor and clock are shared with library sync. */
internal class ExtensionSync(private val engine: SyncEngine) {
    private val session get() = engine.session
    private val clock get() = engine.clock
    private val random get() = engine.random
    private val anchor get() = engine.monotonicAnchor

    /**
     * Runs the one-time first upload of eligible local custom repositories and installed
     * extensions strictly after a completed pull (`cursor != null && !fullResync`).
     *
     * Never sends removals or uninstalls. Remains due (`extensionsSeeded = false`) while
     * `features.extensions` is false or if interrupted/discarded before every queued edit receives
     * an answer (a limit refusal counts as an answer). Suppressed after [suppressAutomaticExtensionUploads].
     */
    suspend fun seedExtensionsAfterPull(
        repos: List<LocalExtensionRepo>,
        extensions: List<LocalInstalledExtension>,
        pushNow: Boolean = true,
    ): ExtensionSeedResult {
        val epoch = session.generation
        if (!session.allows(epoch)) return ExtensionSeedResult(completed = false)
        val prep = session.extensionTransaction(epoch) prep@{
            val current = state() ?: return@prep null

            if (current.extensionsSeeded) return@prep true to 0
            if (current.cursor == null || current.fullResync || current.extensionsSeedSuppressed || !current.features.extensions) {
                return@prep null
            }
            if (current.extensionsSeedInFlight) {
                maybeFinishExtensionSeed()
                return@prep (state()?.extensionsSeeded == true) to 0
            }
            val answers = extensionAnswers().mapTo(HashSet()) { it.target to it.slot }
            pruneOrphanedAutomaticExtensionEdits()
            val cloudRepos = storedRepos().associateBy { it.repoId }
            val cloudSources = storedSources().associateBy { it.sourceId }
            // Custom repos that are locally present AND either already live on the cloud or queued to become live.
            val localLiveOrQueuedRepoIds = HashSet<String>()
            var queued = 0

            for ((parsed, local) in automaticTargets(repos)) {
                val cloud = cloudRepos[parsed.repoId]
                val ref = RecordRef(RecordKind.REPO, parsed.repoId)
                val latest = queuedFor(ref, 0).lastOrNull { it.rejection == null }
                val pending = latest?.edit as? SyncEdit.PutRepo
                if (pending?.added == false && latest?.batch == null) continue
                val adding = pending != null && pending.added != false
                if (cloud != null && !cloud.added && !adding) continue
                if (adding || cloud?.added == true) localLiveOrQueuedRepoIds += parsed.repoId
                if ((ref to local.platform.name) in answers) continue
                if (cloud != null) {
                    val slotPresent = when (local.platform) {
                        ExtensionPlatform.ANDROID -> cloud.android != null
                        ExtensionPlatform.DESKTOP -> cloud.desktop != null
                    }
                    if (slotPresent) continue
                }
                val entry = queueRepoAdd(
                    indexUrl = local.indexUrl,
                    platform = local.platform,
                    name = if (cloud == null || cloud.name == null) local.name else null,
                    publicKey = local.publicKey,
                    onlyIfMissing = true,
                    clock = clock,
                    anchor = anchor,
                )
                if (entry != null) {
                    queued++
                    localLiveOrQueuedRepoIds += parsed.repoId
                }
            }

            val seenSources = HashSet<String>()
            for (ext in extensions) {
                val sourceId = SyncRepoUrls.sourceIdForPackage(ext.packageName) ?: continue
                if (!seenSources.add(sourceId)) continue
                when (val classified = SyncRepoUrls.classify(ext.repoIndexUrl)) {
                    SyncRepoUrl.Official -> Unit
                    is SyncRepoUrl.Eligible -> {
                        // Require the custom repo to be locally present and live/queued (never upload local orphans).
                        if (classified.repoId !in localLiveOrQueuedRepoIds) continue
                    }
                    SyncRepoUrl.LocalOnly -> continue
                }
                if (cloudSources[sourceId] != null || (RecordRef(RecordKind.SOURCE, sourceId) to "SOURCE") in answers) continue
                val entry = queueSourceInstall(
                    packageName = ext.packageName,
                    repoIndexUrl = ext.repoIndexUrl,
                    name = ext.name,
                    lang = ext.lang,
                    onlyIfMissing = true,
                    clock = clock,
                    anchor = anchor,
                )
                if (entry != null) queued++
            }

            val hasAutoPending = hasPendingAutomaticExtensionEdits()
            if (queued == 0 && !hasAutoPending) {
                saveState(checkNotNull(state()).copy(extensionsSeeded = true, extensionsSeedInFlight = false))
                return@prep Pair(true, 0)
            }
            saveState(checkNotNull(state()).copy(extensionsSeedInFlight = true))
            Pair(false, queued)
        } ?: return ExtensionSeedResult(completed = false)

        if (prep.first) return ExtensionSeedResult(completed = true, queued = 0)
        val queuedCount = prep.second
        if (!pushNow || session.extensionTransaction(epoch) { hasActionableExtensionEdits(clock.wallMillis()) } != true) {
            return ExtensionSeedResult(completed = false, queued = queuedCount)
        }

        val report = engine.sync()
        val done = session.extensionTransaction(epoch) { state()?.extensionsSeeded } == true
        return ExtensionSeedResult(completed = done, queued = queuedCount, report = report)
    }

    /**
     * After any completed pull while the local switch and `features.extensions` are ON (and not
     * suppressed by Desktop Replace), queues `PutRepo(..., onlyIfMissing = true)` for any locally
     * present eligible repository whose cloud record is live (`added = true`) and missing this
     * device's platform slot. Never fills a removed repo and never overwrites an existing slot.
     *
     * Returns the number of slot-fill edits queued.
     */
    suspend fun fillMissingPlatformSlots(repos: List<LocalExtensionRepo>): Int {
        val epoch = session.generation
        if (!session.allows(epoch)) return 0
        return session.extensionTransaction(epoch) fill@{
            val current = state() ?: return@fill 0

            if (current.cursor == null || current.fullResync) return@fill 0
            if (current.extensionsSeedSuppressed || !current.features.extensions) return@fill 0
            val cloudRepos = storedRepos().associateBy { it.repoId }
            var queued = 0
            for ((parsed, local) in automaticTargets(repos)) {
                val cloud = cloudRepos[parsed.repoId] ?: continue
                if (!cloud.added) continue
                val slotMissing = when (local.platform) {
                    ExtensionPlatform.ANDROID -> cloud.android == null
                    ExtensionPlatform.DESKTOP -> cloud.desktop == null
                }
                if (!slotMissing) continue
                val entry = queueRepoAdd(
                    indexUrl = local.indexUrl,
                    platform = local.platform,
                    name = if (cloud.name == null) local.name else null,
                    publicKey = local.publicKey,
                    onlyIfMissing = true,
                    clock = clock,
                    anchor = anchor,
                )
                if (entry != null) queued++
            }
            queued
        } ?: 0
    }

    /** Group before validation: dropping a corrupt pin first could publish an unsigned alias. */
    private fun automaticTargets(repos: List<LocalExtensionRepo>): List<Pair<SyncRepoUrl.Eligible, LocalExtensionRepo>> =
        repos.mapNotNull { local ->
            (SyncRepoUrls.classify(local.indexUrl) as? SyncRepoUrl.Eligible)?.let { it to local }
        }.groupBy { (url, local) -> url.repoId to local.platform }.values.mapNotNull { aliases ->
            val first = aliases.first()
            if (first.second.platform == ExtensionPlatform.DESKTOP) {
                if (aliases.any { it.first.normalizedUrl != first.first.normalizedUrl } ||
                    conflictingDesktopKeys(aliases.map { it.second.publicKey })
                ) return@mapNotNull null
            }
            first
        }

    private suspend fun SyncTransaction.hasPendingAutomaticExtensionEdits(): Boolean {
        var after = 0L
        while (true) {
            val page = queuedExtensions(after, SCAN_PAGE)
            if (page.isEmpty()) return false
            if (page.any { it.rejection == null && it.edit.isAutomaticExtensionWrite }) return true
            after = page.last().position
        }
    }

    class ExtPushed(
        val report: SyncReport,
        val refused: SyncRemoteException? = null,
        val pushedAny: Boolean = false,
        val lastCursorOk: Boolean = false,
        val mustPull: Boolean = false,
        val pausedClockAhead: Boolean = false,
        val yielded: Boolean = false,
    )

    private class ExtSettled(
        val answered: Int,
        val parked: Int,
        val restamped: Boolean,
        val pausedClockAhead: Boolean,
        val disabled: Boolean,
        val anchor: MonotonicAnchor?,
        val limitRefusals: List<ExtensionLimitRefusal>,
        val hadRefusal: Boolean,
        val cursorOk: Boolean,
    )

    private data class Batch(
        val entries: List<QueuedEdit>,
        val repeated: Boolean,
        val cursor: String?,
    )

    /** Bounded work, including refused requests. Every selection yields to fresh library or lock work. */
    suspend fun push(deviceId: String, start: SyncReport): ExtPushed {
        var report = start
        var restamps = 0
        var retokened = false
        var pushed = false
        var cursorOk = false
        var pull = false
        val epoch = session.generation
        val guard = { session.allows(epoch) }

        fun done(yielded: Boolean = false) = ExtPushed(
            report, pushedAny = pushed, lastCursorOk = cursorOk, mustPull = pull || yielded, yielded = yielded,
        )

        suspend fun defer(failure: SyncRemoteException): ExtPushed {
            if (failure.failure in ACCOUNT_HALTS) throw failure
            if (failure.throttled) return ExtPushed(report, failure, mustPull = true)
            val until = session.extensionTransaction(epoch) {
                val previous = extensionAttempt()
                val failed = previous.copy(
                    failure = failure.failure,
                    failures = previous.failures + 1,
                    retryAfterSeconds = (failure.retryAfterSeconds ?: 0L).coerceIn(0L, 86_400L),
                )
                val retry = clock.wallMillis() + failed.delayMillis
                saveExtensionAttempt(failed.copy(retryAtMillis = retry))
                retry
            } ?: return done(true)
            report = report.copy(extensionFailure = failure.failure, extensionRetryAtMillis = until)
            pull = true
            return done()
        }

        repeat(MAX_EXTENSION_BATCHES_PER_ROUND) {
            val libraryGeneration = session.libraryGeneration
            val maySend = { guard() && session.libraryGeneration == libraryGeneration }
            var yield = false
            var selectedReport = report
            val next = session.extensionTransaction(epoch) select@{
                val current = session.requireDevice(state(), deviceId)
                if (!current.features.extensions) return@select null
                // A pull owed to an accepted whole-list action is library work too.
                if (sendable(1).isNotEmpty() || hasPendingReconcile() ||
                    pendingHiddenLock()?.let { it.rejection == null && it.batch == null } == true
                ) {
                    yield = true
                    return@select null
                }
                val retained = if (current.extensionsSeedSuppressed) discardAutomaticUploads() else null
                val now = clock.wallMillis()
                val attempt = currentAttempt(now)
                if (attempt.retryAtMillis > now) {
                    selectedReport = report.copy(extensionFailure = attempt.failure, extensionRetryAtMillis = attempt.retryAtMillis)
                    return@select null
                }
                val waiting = retained ?: unansweredExtensions()
                if (waiting.isNotEmpty()) {
                    if (waiting.any { validateAndNormalizeExtensionEdit(it.edit) != it.edit || it.batch != waiting.first().batch }) {
                        var parked = 0
                        for (entry in waiting) {
                            recordAnswer(entry)
                            if (park(entry, Rejection.INVALID)) parked++
                        }
                        selectedReport = report.copy(extensionRejected = report.extensionRejected + parked)
                    } else {
                        return@select Batch(waiting, true, attempt.frozenCursor)
                    }
                }
                pruneOrphanedAutomaticExtensionEdits()
                maybeFinishExtensionSeed()
                val chosen = selectExtensionBatch(attempt) ?: run {
                    maybeFinishExtensionSeed()
                    return@select null
                }
                val cursor = engine.pushCursorForSend(current)
                val token = SyncIds.random(random)
                val frozen = chosen.map { it.copy(batch = token).also { item -> replace(item) } }
                saveExtensionAttempt(attempt.copy(frozenCursor = cursor))
                // Reserve only corrected ticks. An ordinary future stamp awaiting rejection must
                // never advance the correction floor. A lost reply followed by OFF or Replace
                // cannot let a different action reuse a tick already sent on this device.
                val correction = frozen.mapNotNull { it.hlc.takeIf(Hlc::isCorrection) }.maxOrNull()
                if (correction != null) {
                    val latest = checkNotNull(state())
                    saveState(latest.copy(extensionsAccepted = Hlc.newest(latest.extensionsAccepted, correction)))
                }
                Batch(frozen, false, cursor)
            }
            if (!guard()) return done(true)
            report = selectedReport
            if (next == null) return done(yield)
            val batch = next.entries
            if (next.repeated) pull = true
            val response = try {
                engine.sendSingles(deviceId, batch, next.cursor, maySend)
            } catch (_: SessionAbortedException) {
                return done(true)
            } catch (failure: SyncRemoteException) {
                if (!guard()) return done(true)
                pull = true
                cursorOk = false
                when {
                    failure.throttled || failure.failure == RemoteFailure.TOKEN_MISMATCH && !retokened -> {
                        session.extensionTransaction(epoch) {
                            batch.forEach { replace(it.copy(batch = null)) }
                            saveExtensionAttempt(ExtensionAttempt())
                        }
                        if (failure.throttled) return ExtPushed(report, failure, mustPull = true)
                        retokened = true
                    }
                    failure.failure == RemoteFailure.INVALID -> {
                        val named = failure.unreadable.filter { it in batch.indices }.toSet()
                        val bad = if (batch.size == 1) setOf(0) else named
                        val parked = session.extensionTransaction(epoch) {
                            var count = 0
                            batch.forEachIndexed { index, entry ->
                                if (index in bad) {
                                    recordAnswer(entry)
                                    if (park(entry, Rejection.INVALID)) count++
                                } else replace(entry.copy(batch = null))
                            }
                            val previous = extensionAttempt()
                            val split = if (bad.isNotEmpty()) ExtensionAttempt() else {
                                // Try the first item once, then bisect only the rejected prefix.
                                val size = if (previous.splitThrough == 0L) 1 else batch.size / 2
                                ExtensionAttempt(splitThrough = batch.last().position, batchLimit = size)
                            }
                            saveExtensionAttempt(split)
                            pruneOrphanedAutomaticExtensionEdits()
                            maybeFinishExtensionSeed()
                            count
                        } ?: return done(true)
                        report = report.copy(pushed = report.pushed + bad.size, extensionRejected = report.extensionRejected + parked)
                    }
                    else -> return defer(failure)
                }
                return@repeat
            }
            if (!guard()) return done(true)
            if (batch.zip(response.results).any { (entry, result) ->
                    result is EditResult.Accepted && result.record.ref != entry.edit.target
                }
            ) return defer(SyncRemoteException(RemoteFailure.UNAVAILABLE, "Unexpected extension response"))

            // A cached clock refusal belongs to an earlier wall reading. Never pair it with today's clock.
            val fresh = if (next.repeated && response.results.any { it is EditResult.Rejected && it.reason == Rejection.CLOCK_AHEAD }) {
                try {
                    engine.call(deviceId, maySend) { engine.noPush { engine.remote.pull(deviceId, null, 1) } }
                } catch (_: SessionAbortedException) {
                    return done(true)
                } catch (failure: SyncRemoteException) {
                    return defer(failure)
                }
            } else null
            val settled = session.extensionTransaction(epoch) {
                val attempt = extensionAttempt()
                val remaining = if (attempt.splitThrough > batch.last().position) {
                    // Count from the successful prefix. Blocked children before it must not mask the tail.
                    var after = batch.last().position
                    var count = 0
                    while (after < attempt.splitThrough && count < MAX_BATCH) {
                        val page = queuedExtensions(after, SCAN_PAGE)
                        if (page.isEmpty()) break
                        count += page.count { it.position <= attempt.splitThrough && it.rejection == null }
                        after = page.last().position
                    }
                    count.coerceAtMost(MAX_BATCH)
                } else 0
                saveExtensionAttempt(if (remaining == 0) ExtensionAttempt() else {
                    ExtensionAttempt(splitThrough = attempt.splitThrough, batchLimit = (remaining + 1) / 2)
                })
                settleExtensions(batch, response, next.cursor, restamps >= MAX_RESTAMPS, fresh?.serverTime,
                    repeated = next.repeated)
            } ?: return done(true)
            pushed = true
            settled.anchor?.let { engine.anchor = it }
            if (settled.restamped) restamps++
            if (settled.hadRefusal) pull = true
            cursorOk = settled.cursorOk && !next.repeated && !settled.hadRefusal
            report = report.copy(
                pushed = report.pushed + settled.answered,
                extensionRejected = report.extensionRejected + settled.parked,
                extensionLimitRefusals = report.extensionLimitRefusals + settled.limitRefusals,
                extensionFailure = null,
                extensionRetryAtMillis = null,
            )
            if (settled.disabled) return done(true)
            if (settled.pausedClockAhead) return ExtPushed(report, pushedAny = true, mustPull = true, pausedClockAhead = true)
        }
        return done(true)
    }

    private suspend fun SyncTransaction.recordAnswer(entry: QueuedEdit, limited: Boolean = false) {
        if (!entry.edit.isAutomaticExtensionWrite && !limited) return
        if (limited) {
            val newer = queuedFor(entry.edit.target, entry.position).filter { it.batch == null && it.rejection == null }
            if (newer.any { !it.edit.isAutomaticExtensionWrite }) return
            // A repo limit applies to the repository, including any other automatic slot waiting behind it.
            dequeueExtensions(newer.map { it.position })
        }
        for (slot in entry.edit.slots()) saveExtensionAnswer(ExtensionAnswer(entry.edit.target, slot, limited))
    }

    private suspend fun SyncTransaction.park(entry: QueuedEdit, reason: Rejection): Boolean {
        if (entry.edit.isAutomaticExtensionWrite || hasNewerUnsentForTarget(entry.edit.target, entry.position)) {
            dequeueExtensions(listOf(entry.position))
            return false
        }
        replace(entry.copy(batch = null, rejection = reason))
        return true
    }

    private suspend fun SyncTransaction.selectExtensionBatch(attempt: ExtensionAttempt): List<QueuedEdit>? {
        val limit = attempt.batchLimit
        val current = state() ?: return null
        val clockPaused = current.serverTime != null && current.extensionsAccepted != null &&
            current.extensionsAccepted.wallMillis > current.serverTime + Hlc.MAX_AHEAD_MILLIS
        if (clockPaused) return null
        val pendingParents = sendableExtensions(Int.MAX_VALUE).mapNotNull { (it.edit as? SyncEdit.PutRepo)?.repoId }.toSet()
        val seenTargets = HashSet<RecordRef>()
        val batch = ArrayList<QueuedEdit>(limit.coerceAtMost(MAX_BATCH))
        var after = 0L
        while (batch.size < limit) {
            val page = queuedExtensions(after, SCAN_PAGE)
            if (page.isEmpty()) break
            for (entry in page) {
                if (batch.size == limit) break
                if (attempt.splitThrough != 0L && entry.position > attempt.splitThrough) {
                    if (batch.isNotEmpty()) return batch
                    saveExtensionAttempt(ExtensionAttempt())
                    return selectExtensionBatch(ExtensionAttempt())
                }
                if (entry.rejection != null || entry.batch != null || !entry.edit.isExtensionEdit) continue
                val clean = validateAndNormalizeExtensionEdit(entry.edit)
                if (clean == null) {
                    recordAnswer(entry)
                    park(entry, Rejection.INVALID)
                    continue
                }
                // A pull can bring an undo between a seed transaction and its first send.
                if (clean.isAutomaticExtensionWrite && extensionWasRemoved(clean.target)) {
                    dequeueExtensions(listOf(entry.position))
                    continue
                }
                if (clean.target in seenTargets) continue
                if (clean is SyncEdit.PutSource && clean.installed) {
                    val parentId = clean.repoId
                    if (parentId != null && SyncRepoUrls.isValidRepoId(parentId)) {
                        if (parentId in pendingParents ||
                            (stored(RecordRef(RecordKind.REPO, parentId))?.record as? SyncRecord.Repo)?.added != true
                        ) continue
                    }
                }
                seenTargets += clean.target
                batch += if (clean == entry.edit) entry else entry.copy(edit = clean)
            }
            after = page.last().position
        }
        // A discarded automatic parent may have been the only thing keeping a seed child
        // eligible. With no request to settle, prune it now so the attempt can finish.
        if (batch.isEmpty() && pendingParents.isNotEmpty()) pruneOrphanedAutomaticExtensionEdits()
        return batch.takeIf { it.isNotEmpty() }
    }

    private suspend fun SyncTransaction.settleExtensions(
        batch: List<QueuedEdit>,
        response: PushResponse,
        sentCursor: String?,
        park: Boolean,
        overrideClockServerTime: Long? = null,
        repeated: Boolean,
    ): ExtSettled {
        val current = checkNotNull(state())
        var floor = current.floor
        var extAccepted = current.extensionsAccepted
        var ahead: Long? = null
        val clockAheadPositions = HashSet<Long>()
        var answered = 0
        var parked = 0
        var anyRejected = false
        var disabled = false
        val limitRefusals = ArrayList<ExtensionLimitRefusal>()

        for ((entry, result) in batch.zip(response.results)) {
            when (result) {
                is EditResult.Accepted -> {
                    recordAnswer(entry)
                    floor = Hlc.newest(floor, result.record.hlc)
                    extAccepted = Hlc.newest(extAccepted, entry.hlc)
                    dequeueExtensions(listOf(entry.position))
                    with(engine) { keepAnswer(result.record, current) }
                    answered++
                }
                is EditResult.Rejected -> {
                    anyRejected = true
                    when {
                        result.reason == Rejection.ID_MISMATCH && result.detail == ExtensionRefusalCodes.EXTENSIONS_DISABLED -> {
                            disabled = true
                            if (entry.edit.isAutomaticExtensionWrite) {
                                dequeueExtensions(listOf(entry.position))
                            } else {
                                // Keep reader action waiting with its original HLC & queuedWallMillis; never park.
                                replace(entry.copy(batch = null))
                            }
                        }
                        result.reason == Rejection.ID_MISMATCH && result.detail == ExtensionRefusalCodes.NOT_FOUND -> {
                            recordAnswer(entry)
                            // Removal/uninstall targeted absent/forgotten entry: drop cleanly.
                            dequeueExtensions(listOf(entry.position))
                            answered++
                        }
                        result.reason == Rejection.QUOTA_EXCEEDED &&
                            (result.detail == ExtensionRefusalCodes.REPOS || result.quotaCode == ExtensionRefusalCodes.SOURCES) -> {
                            val kind = if (result.detail == ExtensionRefusalCodes.REPOS) {
                                ExtensionLimitRefusal.Kind.REPOS
                            } else {
                                ExtensionLimitRefusal.Kind.SOURCES
                            }
                            // A lost limit reply may arrive after a pull already confirmed this
                            // target live. The cached refusal cannot re-block a missing slot.
                            val liveSince = repeated && stored(entry.edit.target)?.record?.isLiveExtension == true
                            recordAnswer(entry, limited = !liveSince)
                            // Report a fresh refusal even if a newer reader edit superseded its
                            // durable notice while the request was in flight.
                            if (!liveSince) limitRefusals += ExtensionLimitRefusal(entry.edit.target, kind)
                            // Completes this attempt: dequeue so it is never resurrected by retryRejected,
                            // never resurrects after a newer removal, and never leaks into generic sync errors.
                            dequeueExtensions(listOf(entry.position))
                            answered++
                        }
                        result.reason == Rejection.CLOCK_AHEAD && !park -> {
                            val serverTime = result.serverTime ?: response.serverTime
                            ahead = if (ahead == null) serverTime else minOf(ahead, serverTime)
                            clockAheadPositions += entry.position
                        }
                        else -> {
                            recordAnswer(entry)
                            if (park(entry, result.reason)) parked++
                            answered++
                        }
                    }
                }
            }
        }

        pruneOrphanedAutomaticExtensionEdits()

        val wallAt = clock.wallMillis()
        val monoAt = clock.monotonicMillis()
        val genAt = clock.generation()
        val effectiveServerTime = overrideClockServerTime ?: response.serverTime
        val nextFeatures = if (disabled) response.features.copy(extensions = false) else response.features
        val (nextCursor, cursorOk) = engine.applyReturnedCursor(current, sentCursor, response)
        var next = current.copy(
            cursor = nextCursor,
            floor = floor,
            extensionsAccepted = extAccepted,
            serverTime = if (repeated && overrideClockServerTime == null) current.serverTime else effectiveServerTime,
            wallAtServerTime = if (repeated && overrideClockServerTime == null) current.wallAtServerTime else wallAt,
            features = if (repeated && !disabled) current.features else nextFeatures,
        )
        var pausedClockAhead = false
        if (ahead != null) {
            val restampServerTime = overrideClockServerTime ?: ahead
            val (updated, paused) = restampExtensions(next, restampServerTime, wallAt, clockAheadPositions)
            next = updated
            pausedClockAhead = paused
        }
        // Atomically record seed completion in the same transaction as its final answer (including limits).
        if (disabled) {
            next = next.copy(extensionsSeedInFlight = false)
        } else if (next.extensionsSeedInFlight && !next.extensionsSeedSuppressed && next.features.extensions &&
            next.cursor != null && !next.fullResync && !hasPendingAutomaticExtensionEdits()
        ) {
            next = next.copy(extensionsSeeded = true, extensionsSeedInFlight = false)
        }
        saveState(next)
        val nextAnchor = monoAt?.let { MonotonicAnchor(effectiveServerTime, wallAt, it, genAt) }
        return ExtSettled(
            answered = answered,
            parked = parked,
            restamped = ahead != null && !pausedClockAhead,
            pausedClockAhead = pausedClockAhead,
            disabled = disabled,
            anchor = nextAnchor.takeUnless { repeated && overrideClockServerTime == null },
            limitRefusals = limitRefusals,
            hadRefusal = anyRejected,
            cursorOk = cursorOk && !anyRejected,
        )
    }

    /**
     * Section 5.4 `clock_ahead` exception for extension edits:
     * Estimates the original server-time instant as `serverTime - elapsed` (0 if elapsed makes no
     * sense or is unavailable), capped at the original wall time, ticking strictly after the
     * preceding accepted/queued extension action (never advancing to the latest library time)
     * while avoiding exact full-HLC collisions on the same millisecond.
     * If the corrected stamp still exceeds `serverTime + MAX_AHEAD_MILLIS`, clears `batch` and
     * pauses extension sending until the window allows.
     */
    private suspend fun SyncTransaction.restampExtensions(
        state: SyncState,
        serverTime: Long,
        wallNow: Long,
        forced: Set<Long>,
    ): Pair<SyncState, Boolean> {
        val limit = serverTime + Hlc.MAX_AHEAD_MILLIS
        var previous = state.extensionsAccepted
        var last: Hlc? = null
        var paused = false
        scanExtensions { entry ->
            if (!entry.edit.isExtensionEdit || entry.rejection != null) return@scanExtensions
            val needsRestamp = entry.position in forced || (entry.batch == null && entry.hlc.wallMillis > limit)
            if (!needsRestamp) {
                previous = Hlc.newest(previous, entry.hlc)
                last = Hlc.newest(last, entry.hlc)
                return@scanExtensions
            }
            val queuedWall = entry.queuedWallMillis
            val elapsed = if (queuedWall != null && wallNow >= queuedWall && wallNow - queuedWall <= serverTime) {
                wallNow - queuedWall
            } else {
                0L
            }
            val estimated = minOf(serverTime - elapsed, entry.hlc.wallMillis).coerceAtLeast(0L)
            val stamp = Hlc.corrected(estimated, state.deviceId, previous)
            if (stamp.wallMillis > limit) {
                replace(entry.copy(batch = null))
                paused = true
            } else {
                replace(entry.copy(hlc = stamp, batch = null))
                previous = stamp
                last = Hlc.newest(last, stamp)
            }
        }
        val validExisting = state.lastQueued?.takeIf { it.wallMillis <= limit }
        return state.copy(lastQueued = Hlc.newest(validExisting, last)) to paused
    }

    /** True if a newer unsent edit exists for [target] after [position] (so parking [position] would create a zombie). */
    private suspend fun SyncTransaction.hasNewerUnsentForTarget(target: RecordRef, position: Long): Boolean =
        queuedFor(target, position).any { it.position > position && it.rejection == null }

    /** Resolve the effective parent after sequence checks and all waiting reader intents. */
    private suspend fun SyncTransaction.pruneOrphanedAutomaticExtensionEdits() {
        val entries = sendableExtensions(Int.MAX_VALUE)
        val parents = entries.filter { it.edit is SyncEdit.PutRepo }.associateBy { it.edit.target.id }
        val drop = mutableListOf<Long>()
        for (entry in entries) {
            val source = entry.edit as? SyncEdit.PutSource ?: continue
            val parentId = source.repoId ?: continue
            if (entry.batch != null || !source.onlyIfMissing || !SyncRepoUrls.isValidRepoId(parentId)) continue
            val pending = parents[parentId]
            if (pending != null) {
                if (pending.batch != null || (pending.edit as SyncEdit.PutRepo).added != false) continue
            } else if ((stored(RecordRef(RecordKind.REPO, parentId))?.record as? SyncRecord.Repo)?.added == true) continue
            drop += entry.position
        }
        dequeueExtensions(drop)
    }

    private suspend fun SyncTransaction.maybeFinishExtensionSeed() {
        val current = state() ?: return
        if (current.extensionsSeedInFlight && !current.extensionsSeedSuppressed && current.features.extensions &&
            current.cursor != null && !current.fullResync && !hasPendingAutomaticExtensionEdits()
        ) {
            saveState(current.copy(extensionsSeeded = true, extensionsSeedInFlight = false))
        }
    }

    private companion object {
        const val SCAN_PAGE = 200
        const val MAX_RESTAMPS = 2
        const val MAX_EXTENSION_BATCHES_PER_ROUND = 4

        /** Failures that halt sync at the account/auth layer even when raised during an extension push. */
        val ACCOUNT_HALTS = setOf(
            RemoteFailure.SIGNED_OUT,
            RemoteFailure.ACCOUNT_NOT_PROVISIONED,
            RemoteFailure.ACCOUNT_DELETING,
            RemoteFailure.ACCOUNT_UNAVAILABLE,
            RemoteFailure.QUOTA_EXCEEDED,
        )
    }
}
