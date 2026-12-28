package io.grimoire.reading.sync

/**
 * One account on a sync service, in memory. It follows the service's rules closely
 * enough to exercise the engine: one sequence, newest stamp wins per field group,
 * membership by revision, deletes as tombstones, replay by client token, and a
 * cursor that expires. The real rules are the service's own; this is not a copy to
 * rely on for them.
 */
class FakeSyncService(private val clock: () -> Long) {
    data class Push(
        val token: String,
        val edits: List<StampedEdit>,
        val lock: StampedHiddenLock? = null,
        val cursor: String? = null,
        val chapterMarks: ChapterMarks? = null,
    )

    private val records = HashMap<RecordRef, SyncRecord>()
    private val storedRepos = HashMap<String, StoredRepo>()
    private val storedSources = HashMap<String, StoredSource>()
    private val blockGroups = HashMap<RecordRef, Long>()
    private val addedFrom = HashMap<RecordRef, Long>()
    private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
    private val devices = HashSet<String>()
    private val receipts = HashMap<String, Pair<Push, PushResponse>>()

    /** Feature flags advertised in every push and pull answer. */
    var features: SyncFeatures = SyncFeatures()
        set(value) {
            if (value.extensions) extensionsMigrated = true
            field = value
        }

    /** True once `extensions` has ever been enabled on this fake account (governs switch-off-after-on). */
    var extensionsMigrated: Boolean = false

    /** Live custom repository limit (50 in production; configurable for tests). */
    var maxRepos: Int = 50

    /** Live installed extension limit (500 in production; configurable for tests). */
    var maxSources: Int = 500

    /** Internal repo state exposed to merge-vector tests (e.g. `removedHlc`, `deletedAt`, per-part stamps). */
    data class StoredRepo(
        val repoId: String,
        var removedHlc: Hlc? = null,
        var name: String? = null,
        var nameHlc: Hlc? = null,
        var android: AndroidRepoTarget? = null,
        var androidHlc: Hlc? = null,
        var desktop: DesktopRepoTarget? = null,
        var desktopHlc: Hlc? = null,
        var seq: Long = 0,
        var deletedAt: Long? = null,
    ) {
        val added: Boolean get() = android != null || desktop != null
        val hlc: Hlc get() = listOfNotNull(removedHlc, androidHlc, desktopHlc, nameHlc).max()
        fun toRecord(): SyncRecord.Repo = if (added) {
            SyncRecord.Repo(repoId, added = true, name = name, android = android, desktop = desktop, seq = seq, hlc = hlc)
        } else {
            SyncRecord.Repo(repoId, added = false, name = null, android = null, desktop = null, seq = seq, hlc = checkNotNull(removedHlc))
        }
    }

    /** Internal source state exposed to merge-vector tests (e.g. `deletedAt`). */
    data class StoredSource(
        val sourceId: String,
        var packageName: String,
        var installed: Boolean,
        var repoId: String? = null,
        var name: String? = null,
        var lang: String? = null,
        var seq: Long = 0,
        var hlc: Hlc,
        var deletedAt: Long? = null,
    ) {
        fun toRecord(): SyncRecord.Source = if (installed) {
            SyncRecord.Source(sourceId, packageName, installed = true, seq = seq, hlc = hlc, repoId = repoId, name = name, lang = lang)
        } else {
            SyncRecord.Source(sourceId, packageName, installed = false, seq = seq, hlc = hlc, repoId = null, name = null, lang = null)
        }
    }

    fun storedRepo(repoId: String): StoredRepo? = storedRepos[repoId]
    fun storedSource(sourceId: String): StoredSource? = storedSources[sourceId]

    /** Simulates a server-side single-record restore of a repository at restore stamp [restoreHlc] (M14). */
    fun restoreRepo(
        repoId: String,
        restoreHlc: Hlc,
        added: Boolean,
        name: String? = null,
        android: AndroidRepoTarget? = null,
        desktop: DesktopRepoTarget? = null,
    ): SyncRecord.Repo {
        extensionsMigrated = true
        val now = clock()
        val stored = if (added) {
            require(android != null || desktop != null) { "Live repo restore requires a platform slot" }
            StoredRepo(
                repoId = repoId,
                removedHlc = restoreHlc,
                name = name,
                nameHlc = name?.let { restoreHlc },
                android = android,
                androidHlc = android?.let { restoreHlc },
                desktop = desktop,
                desktopHlc = desktop?.let { restoreHlc },
                seq = ++seq,
                deletedAt = null,
            )
        } else {
            StoredRepo(
                repoId = repoId,
                removedHlc = restoreHlc,
                seq = ++seq,
                deletedAt = now,
            )
        }
        storedRepos[repoId] = stored
        val record = stored.toRecord()
        records[record.ref] = record
        return record
    }

    /** Simulates a server-side single-record restore of an extension at restore stamp [restoreHlc]. */
    fun restoreSource(
        sourceId: String,
        packageName: String,
        restoreHlc: Hlc,
        installed: Boolean,
        repoId: String? = null,
        name: String? = null,
        lang: String? = null,
    ): SyncRecord.Source {
        extensionsMigrated = true
        val now = clock()
        val stored = if (installed) {
            StoredSource(
                sourceId = sourceId,
                packageName = packageName,
                installed = true,
                repoId = repoId,
                name = name,
                lang = lang,
                seq = ++seq,
                hlc = restoreHlc,
                deletedAt = null,
            )
        } else {
            StoredSource(
                sourceId = sourceId,
                packageName = packageName,
                installed = false,
                seq = ++seq,
                hlc = restoreHlc,
                deletedAt = now,
            )
        }
        storedSources[sourceId] = stored
        val record = stored.toRecord()
        records[record.ref] = record
        return record
    }

    /** Returns the equivalent of `GET /v1/extensions` from current fake state. */
    fun listExtensions(): AccountExtensions {
        val hasHidden = lock?.enabled == true ||
            records.values.any { it is SyncRecord.Category && it.hidden }
        return AccountExtensions(
            repos = storedRepos.values.map { it.toRecord() }.sortedBy { it.repoId },
            sources = storedSources.values.map { it.toRecord() }.sortedBy { it.sourceId },
            hasHiddenContent = hasHidden,
            nextToken = null,
        )
    }

    /** Whether each pull sent `blocks = true`. */
    val pullBlocksRequested = ArrayList<Boolean>()

    /** Pretends the service ignores unknown `chapterMarks` input and omits it from the answer. */
    var ignoreChapterMarks = false

    /** Refuses individual chapters in a `chapterMarks` push by `(position, mark)` -> `(reason, quotaCode)`. */
    var refuseChapterMarks: (Int, ChapterMark) -> Pair<Rejection, String?>? = { _, _ -> null }

    /** Marks individual chapters in a `chapterMarks` push as `absent` (removed by a restore after the stamp). */
    var absentChapterMarks: (Int, ChapterMark) -> Boolean = { _, _ -> false }

    /** Forces `pullNeeded = true` on `chapterMarks` answers. */
    var forcePullNeeded = false

    /** Cap on `records` returned inside `ChapterMarksApplied` before switching to `pullNeeded = true`. */
    var maxChapterMarksRecords = 200

    /** Packs eligible chapter records into `ChapterBlock`s when `blocks = true` and `features.blocks` is true. */
    var packBlocks = true

    /** Optional hook to shape `(changes, blocks)` returned by a pull when `blocks = true`. */
    var customPullBlocks: ((List<SyncRecord>) -> Pair<List<SyncRecord>, List<ChapterBlock>>)? = null

    /** Advances the service sequence (e.g., simulating a history-only entry or hidden change). */
    fun bumpSeq(): Long = ++seq

    /** Current service head sequence. */
    val headSeq: Long get() = seq

    /** The account's hidden-categories lock. */
    var lock: HiddenLockRecord? = null
        private set
    private var seq = 0L
    private var pruneFloor = 0L
    private var epoch = 1L

    val pushes = ArrayList<Push>()
    var pulls = 0

    /** Every push, by its token, and every pull, in the order they came. */
    val calls = ArrayList<String>()

    /** The account is at its daily limit: every push with a new token is turned away, and nothing of it applied. */
    var capped = false

    /**
     * How many changes the account may still send, or null for no limit. A push of more is
     * turned away whole, with the wait until it fits, as the service does.
     */
    var allowance: Int? = null
    var registrations = 0

    /** The next registration fails with this. */
    var failRegistration: SyncRemoteException? = null

    /** The next pull fails with this. */
    var refusePull: SyncRemoteException? = null
    var pageSize = Int.MAX_VALUE

    /** The next push is applied, but its answer never arrives. */
    var loseNextPushAnswer = false

    /** The pull with this number, counting from 1, fails. */
    var failPull: Int? = null
    var beforePull: (suspend () -> Unit)? = null
    var beforePush: (() -> Unit)? = null

    /** The push with this number, counting from 1, fails before anything is applied. */
    var failPush: Int? = null

    /** Each coming push fails with the next of these, before anything is applied. */
    val failPushes = ArrayDeque<RemoteFailure>()

    /** A push holding an edit this accepts is refused whole, as one the service cannot read. */
    var unreadable: (SyncEdit) -> Boolean = { false }

    /** The places the service names when it refuses a push as unreadable. It names none by default. */
    var named: (List<StampedEdit>) -> List<Int> = { emptyList() }

    /** The service names every edit it cannot read, as the real one does. */
    fun nameTheUnreadable() {
        named = { edits -> edits.indices.filter { unreadable(edits[it].edit) } }
    }

    /** The detail of a refusal of a Book Locker file, such as `file_missing`; null takes the file. */
    var refuseFile: (NovelFile) -> String? = { null }

    fun record(ref: RecordRef): SyncRecord? = records[ref]

    /** Every record that is not deleted. */
    fun live(): Map<RecordRef, SyncRecord> = records.filterValues { it !is SyncRecord.Deleted }

    fun forgetDevices() = devices.clear()

    /** Another device set the lock. */
    fun setLock(value: HiddenLock, hlc: Hlc): HiddenLockRecord =
        HiddenLockRecord(value.enabled, value.pin, ++seq, hlc).also { lock = it }

    /** The service answers locks with nothing: as one that does not know them. */
    var ignoreLocks = false

    /** Removes every tombstone, as the service does once they are old. */
    fun prune() {
        val gone = records.values.filterIsInstance<SyncRecord.Deleted>()
        gone.forEach { records.remove(it.ref) }
        pruneFloor = maxOf(pruneFloor, gone.maxOfOrNull { it.seq } ?: 0)
    }

    /** The account's data was put back as a whole: every cursor from before is refused. */
    fun reset() {
        epoch++
    }

    /** Adds a record of a kind the engine does not keep, as a newer client would have. */
    fun insertOther(ref: RecordRef, hlc: Hlc) {
        records[ref] = SyncRecord.Other(ref, ++seq, hlc)
    }

    val remote = object : SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) {
            failRegistration?.let { failRegistration = null; throw it }
            registrations++
            devices += deviceId
        }

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
            push(deviceId, clientToken, edits, null, null, null)

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
        ): PushResponse = push(deviceId, clientToken, edits, hiddenLock, null, null)

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
            cursor: String?,
            chapterMarks: ChapterMarks?,
        ): PushResponse {
            beforePush?.invoke()
            val sent = Push(clientToken, edits, hiddenLock, cursor, chapterMarks)
            pushes += sent
            calls += "push $clientToken"
            failPushes.removeFirstOrNull()?.let { throw SyncRemoteException(it) }
            if (pushes.size == failPush) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            val receipt = receipts[clientToken]
            if (capped && receipt == null) {
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 40_000, throttled = true)
            }
            val cost = when {
                chapterMarks != null ->
                    if (chapterMarks.chapters.size < ChapterMarks.MIN_LIST_SIZE) chapterMarks.chapters.size
                    else ((chapterMarks.chapters.size + 39) / 40).coerceAtLeast(1)
                else -> edits.size
            }
            allowance?.let { left ->
                if (receipt == null) {
                    if (cost > left) {
                        throw SyncRemoteException(
                            RemoteFailure.UNAVAILABLE, "Words nobody reads", retryAfterSeconds = (cost - left) * CHANGE_SECONDS, throttled = true,
                        )
                    }
                    allowance = left - cost
                }
            }
            // Section 3: cursor is not part of the comparison when a clientToken is repeated.
            if (receipt != null && receipt.first.copy(cursor = null) != sent.copy(cursor = null)) {
                throw SyncRemoteException(RemoteFailure.TOKEN_MISMATCH)
            }
            // A malformed lock costs the whole push, as on the service.
            if (receipt == null && hiddenLock != null && !hiddenLock.lock.isValid) throw SyncRemoteException(RemoteFailure.INVALID)
            if (receipt == null && chapterMarks != null && !ignoreChapterMarks) {
                if (!features.chapterMarks) throw SyncRemoteException(RemoteFailure.INVALID, "chapterMarks is not supported.")
                validateChapterMarks(edits, hiddenLock, chapterMarks)
            }
            // A push answered before is answered the same way again, whatever has changed since.
            if (receipt == null && edits.any { unreadable(it.edit) }) {
                throw SyncRemoteException(RemoteFailure.INVALID, unreadable = named(edits))
            }
            val now = clock()
            val response = if (receipt != null) {
                receipt.second.copy(features = features)
            } else {
                val headBefore = seq
                val lockBefore = lock
                val results = edits.map { apply(it, now) }
                val lockResult = hiddenLock?.takeUnless { ignoreLocks }?.let { applyLock(it, now) }
                val marksResult = chapterMarks?.takeUnless { ignoreChapterMarks }?.let { applyChapterMarks(it, now) }
                val lockChanged = lock != lockBefore
                val fullResultVisible = marksResult !is ChapterMarksResult.Applied || !marksResult.applied.pullNeeded
                val nextCursor = if (features.pushCursor && !lockChanged && fullResultVisible && isAtHead(cursor, headBefore)) {
                    "c1.$epoch.$seq"
                } else null
                PushResponse(
                    results = results,
                    serverTime = now,
                    hiddenLock = lockResult,
                    cursor = nextCursor,
                    chapterMarks = marksResult,
                    features = features,
                ).also { receipts[clientToken] = sent to it }
            }
            if (loseNextPushAnswer) {
                loseNextPushAnswer = false
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            }
            return response
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
            pull(deviceId, cursor, limit, blocks = false)

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
            beforePull?.invoke()
            pullBlocksRequested += blocks
            calls += "pull"
            refusePull?.let { refusePull = null; throw it }
            if (++pulls == failPull) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            val head = seq
            val (from, fullFrom) = if (cursor == null) 0L to head else parse(cursor, head)
            val waiting = records.values.filter { it.seq in (from + 1)..head }.sortedBy { it.seq }
            val useBlocks = blocks && features.blocks
            val pageLimit = if (useBlocks) minOf(2_000, pageSize) else minOf(limit, pageSize)
            val selected = waiting.take(pageLimit)
            val next = if (selected.size < waiting.size) selected.last().seq else head
            val unfinished = fullFrom?.takeIf { next != head }
            // The lock comes with the page whose range holds its place in the sequence.
            val held = lock?.takeIf { !ignoreLocks && it.seq in (from + 1)..next }
            val (changes, packedBlocks) = if (useBlocks) {
                customPullBlocks?.invoke(selected) ?: if (packBlocks) packChapterBlocks(selected) else (selected to emptyList())
            } else {
                selected to emptyList()
            }
            return PullResponse(
                changes = changes,
                cursor = "c1.$epoch.$next" + (unfinished?.let { ".$it" } ?: ""),
                upToDate = next == head,
                serverTime = clock(),
                hiddenLock = held,
                blocks = packedBlocks,
                features = features,
            )
        }
    }

    private fun isAtHead(cursor: String?, headBefore: Long): Boolean {
        if (cursor == null) return false
        val parts = cursor.split('.')
        if (parts.size != 3 || parts[0] != "c1") return false
        if (parts[1] != "$epoch") return false
        val at = parts[2].toLongOrNull() ?: return false
        return at == headBefore
    }

    private fun validateChapterMarks(edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?, marks: ChapterMarks) {
        if (edits.isNotEmpty() || hiddenLock != null) throw SyncRemoteException(RemoteFailure.INVALID)
        if (marks.chapters.isEmpty() || marks.chapters.size > ChapterMarks.MAX_CHAPTERS) {
            throw SyncRemoteException(RemoteFailure.INVALID)
        }
        if (marks.firstReadAt != null && !marks.read) throw SyncRemoteException(RemoteFailure.INVALID)
        val seen = HashSet<String>(marks.chapters.size)
        for (ch in marks.chapters) {
            if (SyncLimits.url(ch.chapterUrl) == null || !seen.add(ch.chapterUrl)) {
                throw SyncRemoteException(RemoteFailure.INVALID)
            }
        }
        if (unreadable(SyncEdit.PutChapterMarks(marks.novelId, marks.read, marks.cause, marks.firstReadAt, marks.chapters))) {
            throw SyncRemoteException(RemoteFailure.INVALID)
        }
    }

    private fun applyChapterMarks(marks: ChapterMarks, now: Long): ChapterMarksResult {
        val stamp = marks.hlc
        if (stamp.wallMillis > now + Hlc.MAX_AHEAD_MILLIS) {
            return ChapterMarksResult.Rejected(Rejection.CLOCK_AHEAD, now)
        }
        val first = marks.firstReadAt
        if (first != null && (first < FIRST_READ_FLOOR || first > stamp.wallMillis)) {
            return ChapterMarksResult.Rejected(Rejection.INVALID_FIRST_READ)
        }
        val refusedByKey = LinkedHashMap<Pair<Rejection, String?>, MutableList<Int>>()
        val absent = ArrayList<Int>()
        val changedRecords = ArrayList<Pair<RecordRef, SyncRecord.ChapterState>>()
        val differing = ArrayList<SyncRecord.ChapterState>()
        var firstSeq: Long? = null
        var lastSeq: Long? = null

        for ((pos, mark) in marks.chapters.withIndex()) {
            refuseChapterMarks(pos, mark)?.let { key ->
                refusedByKey.getOrPut(key) { ArrayList() } += pos
                continue
            }
            val chapterId = SyncIds.chapterId(marks.novelId, mark.chapterUrl)
            val ref = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
            if (absentChapterMarks(pos, mark)) {
                records.remove(ref)
                absent += pos
                continue
            }
            val before = records[ref]
            var group = if (before == null) Group.CHANGED else Group.SAME
            var chapter = before as? SyncRecord.ChapterState
                ?: SyncRecord.ChapterState(chapterId, marks.novelId, mark.chapterUrl, false, seq = 0, hlc = stamp)

            fun <T> newest(field: String, current: T, value: T, set: (T) -> Unit) {
                val at = stamps[ref to field]
                group = group and when {
                    at == null || stamp > at -> {
                        set(value)
                        stamps[ref to field] = stamp
                        Group.CHANGED
                    }
                    current == value -> Group.SAME
                    else -> Group.LOST
                }
            }

            newest("read", chapter.read, marks.read) { chapter = chapter.copy(read = it) }
            if (first != null && (chapter.firstReadAt ?: Long.MAX_VALUE) > first) {
                chapter = chapter.copy(firstReadAt = first)
                group = Group.CHANGED
            }
            val hasLabel = mark.chapterTitle != null || mark.chapterNumber != null
            if (hasLabel && group != Group.LOST) {
                newest("label", chapter.chapterTitle to chapter.chapterNumber, mark.chapterTitle to mark.chapterNumber) {
                    chapter = chapter.copy(chapterTitle = it.first, chapterNumber = it.second)
                }
            }
            val finalRecord = if (group == Group.CHANGED) {
                val s = ++seq
                if (firstSeq == null) firstSeq = s
                lastSeq = s
                val stored = chapter.copy(seq = s, hlc = checkNotNull(Hlc.newest(before?.hlc, stamp)))
                records[ref] = stored
                changedRecords += ref to stored
                stored
            } else {
                checkNotNull(before as SyncRecord.ChapterState)
            }
            val differs = finalRecord.read != marks.read ||
                (hasLabel && (finalRecord.chapterTitle != mark.chapterTitle || finalRecord.chapterNumber != mark.chapterNumber)) ||
                (first != null && finalRecord.firstReadAt != first) ||
                finalRecord.hlc > stamp ||
                finalRecord.progress != null
            if (differs) differing += finalRecord
        }
        // Track which chapters belong to the same whole-list block for pull packing.
        if (lastSeq != null && changedRecords.size >= ChapterMarks.MIN_LIST_SIZE) {
            for ((ref, _) in changedRecords) blockGroups[ref] = lastSeq
        }
        val refused = refusedByKey.map { (key, positions) -> RefusedMarks(key.first, key.second, positions) }
        val pullNeeded = forcePullNeeded || differing.size > maxChapterMarksRecords
        val seqs = if (firstSeq != null && lastSeq != null) SeqRange(firstSeq, lastSeq) else null
        return ChapterMarksResult.Applied(
            ChapterMarksApplied(
                seqs = seqs,
                records = if (pullNeeded) emptyList() else differing,
                pullNeeded = pullNeeded,
                absent = absent,
                refused = refused,
            ),
        )
    }

    private fun packChapterBlocks(records: List<SyncRecord>): Pair<List<SyncRecord>, List<ChapterBlock>> {
        val chaptersByNovel = LinkedHashMap<String, MutableList<SyncRecord.ChapterState>>()
        val other = ArrayList<SyncRecord>()
        for (record in records) {
            if (record is SyncRecord.ChapterState) {
                chaptersByNovel.getOrPut(record.novelId) { ArrayList() } += record
            } else {
                other += record
            }
        }
        val blocks = ArrayList<ChapterBlock>()
        for ((novelId, list) in chaptersByNovel) {
            if (list.size < ChapterMarks.MIN_LIST_SIZE) {
                other += list
                continue
            }
            val byGroup = list.groupBy { blockGroups[it.ref] ?: it.seq }
            for ((_, group) in byGroup) {
                if (group.size < ChapterMarks.MIN_LIST_SIZE) {
                    other += group
                    continue
                }
                val blockSeq = group.maxOf { it.seq }
                val base = group.first()
                val rows = group.map { ch ->
                    val derived = SyncIds.chapterId(novelId, ch.chapterUrl)
                    ChapterBlockRow(
                        chapterUrl = ch.chapterUrl,
                        chapterId = ch.chapterId.takeIf { it != derived },
                        chapterTitle = ch.chapterTitle,
                        chapterNumber = ch.chapterNumber,
                        progress = ch.progress,
                        read = ch.read.takeIf { it != base.read },
                        hlc = ch.hlc.takeIf { it != base.hlc },
                        firstReadAt = ch.firstReadAt.takeIf { it != null && it != base.firstReadAt },
                        noFirstRead = ch.firstReadAt == null && base.firstReadAt != null,
                    )
                }
                blocks += ChapterBlock(novelId, blockSeq, base.read, base.hlc, base.firstReadAt, rows)
            }
        }
        return other to blocks
    }

    /** Answers each lock pushed in place of the service's rule, when it returns one. */
    var lockAnswer: (StampedHiddenLock) -> HiddenLockResult? = { null }

    private fun applyLock(sent: StampedHiddenLock, now: Long): HiddenLockResult {
        lockAnswer(sent)?.let { return it }
        if (sent.hlc.wallMillis > now + Hlc.MAX_AHEAD_MILLIS) return HiddenLockResult.Rejected(Rejection.CLOCK_AHEAD, now)
        val current = lock
        return when {
            current == null || sent.hlc > current.hlc ->
                HiddenLockResult.Accepted(EditResult.Outcome.APPLIED, setLock(sent.lock, sent.hlc))
            current.hlc == sent.hlc -> HiddenLockResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current)
            else -> HiddenLockResult.Accepted(EditResult.Outcome.SUPERSEDED, current)
        }
    }

    private fun parse(cursor: String, head: Long): Pair<Long, Long?> {
        val parts = cursor.split('.')
        val from = parts[2].toLong()
        val fullFrom = parts.getOrNull(3)?.toLong()
        if (parts[1] != "$epoch" || from > head || (fullFrom ?: 0) > head || pruneFloor > maxOf(from, fullFrom ?: 0)) {
            throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
        }
        return from to fullFrom
    }

    private enum class Group {
        CHANGED, SAME, LOST;

        infix fun and(other: Group) = when {
            this == CHANGED || other == CHANGED -> CHANGED
            this == LOST || other == LOST -> LOST
            else -> SAME
        }
    }

    private fun apply(sent: StampedEdit, now: Long): EditResult {
        val (edit, stamp) = sent
        if (stamp.wallMillis > now + Hlc.MAX_AHEAD_MILLIS) return EditResult.Rejected(Rejection.CLOCK_AHEAD, now)
        val ref = edit.target
        val before = records[ref]
        var group = if (before == null) Group.CHANGED else Group.SAME

        fun <T> newest(field: String, current: T, value: T, set: (T) -> Unit) {
            val at = stamps[ref to field]
            group = group and when {
                at == null || stamp > at -> {
                    set(value)
                    stamps[ref to field] = stamp
                    Group.CHANGED
                }
                current == value -> Group.SAME
                else -> Group.LOST
            }
        }

        val after: SyncRecord = when (edit) {
            is SyncEdit.PutNovel -> {
                var novel = before as? SyncRecord.Novel
                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = stamp)
                edit.file?.let { file ->
                    val held = novel.file
                    val detail = if (edit.sourceId != LocalBooks.SOURCE_ID && !features.sourceBookFiles) {
                        "invalid_file"
                    } else refuseFile(file)
                        ?: "invalid_file".takeIf { held != null && held.sha256 == file.sha256 && (held.size != file.size || held.format != file.format) }
                    if (detail != null) {
                        val reason = if (detail == "book_storage") Rejection.QUOTA_EXCEEDED else Rejection.ID_MISMATCH
                        return EditResult.Rejected(reason, detail = detail)
                    }
                    newest<NovelFile?>("file", novel.file, file) { novel = novel.copy(file = it) }
                }
                edit.membership?.takeIf { it.inLibrary != novel.inLibrary }?.let { choice ->
                    val current = choice.baseRevision >= novel.membershipRevision
                    val removalWins = !choice.inLibrary && choice.baseRevision >= (addedFrom[ref] ?: 0)
                    group = group and if (current || removalWins) {
                        novel = novel.copy(inLibrary = choice.inLibrary, membershipRevision = novel.membershipRevision + 1)
                        if (choice.inLibrary) addedFrom[ref] = choice.baseRevision
                        Group.CHANGED
                    } else Group.LOST
                }
                edit.snapshot?.let { value -> newest<NovelSnapshot?>("snapshot", novel.snapshot, value) { novel = novel.copy(snapshot = it) } }
                edit.overrides?.let { value -> newest<NovelOverrides?>("overrides", novel.overrides, value) { novel = novel.copy(overrides = it) } }
                edit.category?.let { value ->
                    newest("category", novel.categoryId, (value as? Choice.Set)?.value) { novel = novel.copy(categoryId = it) }
                }
                edit.rating?.let { value ->
                    newest("rating", novel.rating, (value as? Choice.Set)?.value) { novel = novel.copy(rating = it) }
                }
                novel
            }
            is SyncEdit.PutCategory -> {
                if (before is SyncRecord.Deleted) return EditResult.Accepted(EditResult.Outcome.SUPERSEDED, before)
                var category = before as? SyncRecord.Category ?: SyncRecord.Category(
                    edit.categoryId, edit.name ?: return EditResult.Rejected(Rejection.CATEGORY_NAME_REQUIRED), 0, false, 0, stamp,
                )
                edit.name?.let { value -> newest("name", category.name, value) { category = category.copy(name = it) } }
                edit.order?.let { value -> newest("order", category.order, value) { category = category.copy(order = it) } }
                edit.hidden?.let { value -> newest("hidden", category.hidden, value) { category = category.copy(hidden = it) } }
                category
            }
            is SyncEdit.DeleteCategory -> {
                if (before !is SyncRecord.Deleted) group = Group.CHANGED
                SyncRecord.Deleted(ref, 0, stamp)
            }
            is SyncEdit.PutChapterState -> {
                val first = edit.firstReadAt
                if (first != null && (first < FIRST_READ_FLOOR || first > stamp.wallMillis)) {
                    return EditResult.Rejected(Rejection.INVALID_FIRST_READ)
                }
                var chapter = before as? SyncRecord.ChapterState
                    ?: SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, false, seq = 0, hlc = stamp)
                edit.read?.let { value -> newest("read", chapter.read, value.read) { chapter = chapter.copy(read = it) } }
                edit.progress?.let { value -> newest<ChapterProgress?>("progress", chapter.progress, value) { chapter = chapter.copy(progress = it) } }
                if (first != null && (chapter.firstReadAt ?: Long.MAX_VALUE) > first) {
                    chapter = chapter.copy(firstReadAt = first)
                    group = Group.CHANGED
                }
                // One field group. An edit whose reading state lost does not set it either.
                if ((edit.chapterTitle != null || edit.chapterNumber != null) && group != Group.LOST) {
                    newest("label", chapter.chapterTitle to chapter.chapterNumber, edit.chapterTitle to edit.chapterNumber) {
                        chapter = chapter.copy(chapterTitle = it.first, chapterNumber = it.second)
                    }
                }
                chapter
            }
            is SyncEdit.PutResume -> {
                val value = SyncRecord.Resume(
                    edit.novelId, edit.chapterId, edit.anchor, 0, stamp, edit.chapterTitle, edit.chapterNumber,
                )
                var resume = before as? SyncRecord.Resume ?: value
                newest("resume", resume.copy(seq = 0, hlc = stamp), value) { resume = it }
                resume
            }
            is SyncEdit.PutRepo -> return applyRepo(edit, stamp, now)
            is SyncEdit.PutSource -> return applySource(edit, stamp, now)
            is SyncEdit.PutChapterMarks -> error("PutChapterMarks is sent via chapterMarks, not edits")
        }
        return when (group) {
            Group.CHANGED -> {
                val stored = after.at(++seq, checkNotNull(Hlc.newest(before?.hlc, stamp)))
                records[ref] = stored
                EditResult.Accepted(EditResult.Outcome.APPLIED, stored)
            }
            Group.SAME -> EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, checkNotNull(before))
            Group.LOST -> EditResult.Accepted(EditResult.Outcome.SUPERSEDED, checkNotNull(before))
        }
    }

    private fun applyRepo(edit: SyncEdit.PutRepo, stamp: Hlc, now: Long): EditResult {
        if (!features.extensions) {
            return EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.EXTENSIONS_DISABLED)
        }
        if (!SyncRepoUrls.isValidRepoId(edit.repoId)) {
            return EditResult.Rejected(Rejection.ID_MISMATCH)
        }
        if (edit.added == false) {
            if (edit.name != null || edit.android != null || edit.desktop != null) {
                return EditResult.Rejected(Rejection.ID_MISMATCH)
            }
        } else {
            // M13: non-removal MUST supply at least one platform part (name-only always rejected).
            if (edit.android == null && edit.desktop == null) {
                return EditResult.Rejected(Rejection.ID_MISMATCH)
            }
            edit.android?.let { a ->
                val parsed = SyncRepoUrls.classify(a.indexUrl) as? SyncRepoUrl.Eligible
                    ?: return EditResult.Rejected(Rejection.ID_MISMATCH)
                if (parsed.normalizedUrl != a.indexUrl || parsed.repoId != edit.repoId) {
                    return EditResult.Rejected(Rejection.ID_MISMATCH)
                }
            }
            edit.desktop?.let { d ->
                val parsed = SyncRepoUrls.classify(d.indexUrl) as? SyncRepoUrl.Eligible
                    ?: return EditResult.Rejected(Rejection.ID_MISMATCH)
                if (parsed.normalizedUrl != d.indexUrl || parsed.repoId != edit.repoId) {
                    return EditResult.Rejected(Rejection.ID_MISMATCH)
                }
                if (d.publicKey != null && !SyncRepoUrls.isValidDesktopPublicKey(d.publicKey)) {
                    return EditResult.Rejected(Rejection.ID_MISMATCH)
                }
            }
            edit.name?.let { name ->
                if (name.isEmpty() || name.codePointCount(0, name.length) > SyncLimits.REPO_NAME) {
                    return EditResult.Rejected(Rejection.ID_MISMATCH)
                }
            }
        }

        val current = storedRepos[edit.repoId]
        val liveCount = storedRepos.values.count { it.added }

        if (current == null) {
            if (edit.added == false) {
                // M6: absent repo + removal -> not_found, nothing created.
                return EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.NOT_FOUND)
            }
            if (liveCount >= maxRepos) {
                return EditResult.Rejected(Rejection.QUOTA_EXCEEDED, detail = ExtensionRefusalCodes.REPOS)
            }
            val created = StoredRepo(
                repoId = edit.repoId,
                name = edit.name,
                nameHlc = edit.name?.let { stamp },
                android = edit.android,
                androidHlc = edit.android?.let { stamp },
                desktop = edit.desktop,
                desktopHlc = edit.desktop?.let { stamp },
                seq = ++seq,
                deletedAt = null,
            )
            storedRepos[edit.repoId] = created
            val record = created.toRecord()
            records[record.ref] = record
            return EditResult.Accepted(EditResult.Outcome.APPLIED, record)
        }

        if (edit.onlyIfMissing) {
            val cutoff = current.removedHlc
            if (!current.added || (cutoff != null && stamp <= cutoff)) {
                return EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current.toRecord())
            }
            val fillAndroid = edit.android != null && current.android == null
            val fillDesktop = edit.desktop != null && current.desktop == null
            if (!fillAndroid && !fillDesktop) {
                return EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current.toRecord())
            }
            // Inherit latest live platform stamp of the version being filled (M4, M7, M15).
            val inherited = checkNotNull(Hlc.newest(current.androidHlc, current.desktopHlc))
            if (fillAndroid) {
                current.android = edit.android
                current.androidHlc = inherited
            }
            if (fillDesktop) {
                current.desktop = edit.desktop
                current.desktopHlc = inherited
            }
            if (edit.name != null && current.name == null) {
                current.name = edit.name
                current.nameHlc = inherited
            }
            current.seq = ++seq
            val record = current.toRecord()
            records[record.ref] = record
            return EditResult.Accepted(EditResult.Outcome.APPLIED, record)
        }

        // Normal edit (onlyIfMissing = false).
        if (edit.added == false) {
            val cutoff = current.removedHlc
            return when {
                cutoff == null || stamp > cutoff -> {
                    val wasLive = current.added
                    current.removedHlc = stamp
                    if (current.androidHlc != null && current.androidHlc!! <= stamp) {
                        current.android = null
                        current.androidHlc = null
                    }
                    if (current.desktopHlc != null && current.desktopHlc!! <= stamp) {
                        current.desktop = null
                        current.desktopHlc = null
                    }
                    if (current.nameHlc != null && current.nameHlc!! <= stamp) {
                        current.name = null
                        current.nameHlc = null
                    }
                    if (wasLive && !current.added) {
                        current.deletedAt = now
                    } else if (current.added) {
                        current.deletedAt = null
                    }
                    current.seq = ++seq
                    val record = current.toRecord()
                    records[record.ref] = record
                    EditResult.Accepted(EditResult.Outcome.APPLIED, record)
                }
                stamp == cutoff && !current.added ->
                    EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current.toRecord())
                else ->
                    EditResult.Accepted(EditResult.Outcome.SUPERSEDED, current.toRecord())
            }
        }

        // Normal add / update (added = true or omitted).
        val cutoff = current.removedHlc
        if (cutoff != null && stamp <= cutoff) {
            return EditResult.Accepted(EditResult.Outcome.SUPERSEDED, current.toRecord())
        }
        if (!current.added && liveCount >= maxRepos) {
            return EditResult.Rejected(Rejection.QUOTA_EXCEEDED, detail = ExtensionRefusalCodes.REPOS)
        }
        var outcome = Group.SAME
        fun <T> mergePart(
            incoming: T?,
            curVal: T?,
            curHlc: Hlc?,
            applyVal: (T, Hlc) -> Unit,
        ) {
            if (incoming == null) return
            outcome = outcome and when {
                curHlc == null || stamp > curHlc -> {
                    applyVal(incoming, stamp)
                    Group.CHANGED
                }
                curVal == incoming -> Group.SAME
                else -> Group.LOST
            }
        }
        mergePart(edit.android, current.android, current.androidHlc) { v, h -> current.android = v; current.androidHlc = h }
        mergePart(edit.desktop, current.desktop, current.desktopHlc) { v, h -> current.desktop = v; current.desktopHlc = h }
        mergePart(edit.name, current.name, current.nameHlc) { v, h -> current.name = v; current.nameHlc = h }
        return when (outcome) {
            Group.CHANGED -> {
                if (current.added) current.deletedAt = null
                current.seq = ++seq
                val record = current.toRecord()
                records[record.ref] = record
                EditResult.Accepted(EditResult.Outcome.APPLIED, record)
            }
            Group.SAME -> EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current.toRecord())
            Group.LOST -> EditResult.Accepted(EditResult.Outcome.SUPERSEDED, current.toRecord())
        }
    }

    private fun applySource(edit: SyncEdit.PutSource, stamp: Hlc, now: Long): EditResult {
        if (!features.extensions) {
            return EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.EXTENSIONS_DISABLED)
        }
        val expectedId = SyncRepoUrls.sourceIdForPackage(edit.packageName)
            ?: return EditResult.Rejected(Rejection.ID_MISMATCH)
        if (edit.sourceId != expectedId) {
            return EditResult.Rejected(Rejection.ID_MISMATCH)
        }
        if (edit.installed) {
            // M12: install requires valid repoId.
            if (!SyncRepoUrls.isValidSourceRepoRef(edit.repoId)) {
                return EditResult.Rejected(Rejection.ID_MISMATCH)
            }
            if (edit.lang != null && !SyncRepoUrls.isValidLanguageTag(edit.lang)) {
                return EditResult.Rejected(Rejection.ID_MISMATCH)
            }
        }

        val current = storedSources[edit.sourceId]
        val liveCount = storedSources.values.count { it.installed }

        if (current == null) {
            if (!edit.installed) {
                // M11: absent source + uninstall -> not_found, nothing created.
                return EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.NOT_FOUND)
            }
            if (liveCount >= maxSources) {
                return EditResult.Rejected(Rejection.QUOTA_EXCEEDED, quotaCode = ExtensionRefusalCodes.SOURCES)
            }
            val created = StoredSource(
                sourceId = edit.sourceId,
                packageName = edit.packageName,
                installed = true,
                repoId = edit.repoId,
                name = edit.name,
                lang = edit.lang,
                seq = ++seq,
                hlc = stamp,
                deletedAt = null,
            )
            storedSources[edit.sourceId] = created
            val record = created.toRecord()
            records[record.ref] = record
            return EditResult.Accepted(EditResult.Outcome.APPLIED, record)
        }

        if (edit.onlyIfMissing) {
            // M10: existing record + onlyIfMissing = true -> AlreadyApplied, unchanged.
            return EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current.toRecord())
        }

        if (stamp > current.hlc) {
            if (edit.installed && !current.installed && liveCount >= maxSources) {
                return EditResult.Rejected(Rejection.QUOTA_EXCEEDED, quotaCode = ExtensionRefusalCodes.SOURCES)
            }
            val wasInstalled = current.installed
            current.packageName = edit.packageName
            current.installed = edit.installed
            if (edit.installed) {
                current.repoId = edit.repoId
                current.name = edit.name
                current.lang = edit.lang
                current.deletedAt = null
            } else {
                current.repoId = null
                current.name = null
                current.lang = null
                if (wasInstalled) current.deletedAt = now
            }
            current.hlc = stamp
            current.seq = ++seq
            val record = current.toRecord()
            records[record.ref] = record
            return EditResult.Accepted(EditResult.Outcome.APPLIED, record)
        }

        if (stamp == current.hlc) {
            val same = if (edit.installed) {
                current.installed && current.repoId == edit.repoId && current.name == edit.name && current.lang == edit.lang
            } else {
                !current.installed
            }
            return EditResult.Accepted(
                if (same) EditResult.Outcome.ALREADY_APPLIED else EditResult.Outcome.SUPERSEDED,
                current.toRecord(),
            )
        }

        return EditResult.Accepted(EditResult.Outcome.SUPERSEDED, current.toRecord())
    }

    private fun SyncRecord.at(seq: Long, hlc: Hlc): SyncRecord = when (this) {
        is SyncRecord.Novel -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Category -> copy(seq = seq, hlc = hlc)
        is SyncRecord.ChapterState -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Resume -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Repo -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Source -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Deleted -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Other -> copy(seq = seq, hlc = hlc)
    }

    companion object {
        /** How long it takes until the account may send one change more. */
        const val CHANGE_SECONDS = 87L

        /** 2020-01-01T00:00:00Z: before any release. */
        const val FIRST_READ_FLOOR = 1_577_836_800_000L
    }
}
