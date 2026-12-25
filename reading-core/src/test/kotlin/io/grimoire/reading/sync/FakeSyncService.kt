package io.grimoire.reading.sync

/**
 * One account on a sync service, in memory. It follows the service's rules closely
 * enough to exercise the engine: one sequence, newest stamp wins per field group,
 * membership by revision, deletes as tombstones, replay by client token, and a
 * cursor that expires. The real rules are the service's own; this is not a copy to
 * rely on for them.
 */
class FakeSyncService(private val clock: () -> Long) {
    data class Push(val token: String, val edits: List<StampedEdit>, val lock: StampedHiddenLock? = null)

    private val records = HashMap<RecordRef, SyncRecord>()
    private val addedFrom = HashMap<RecordRef, Long>()
    private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
    private val devices = HashSet<String>()
    private val receipts = HashMap<String, Pair<Push, PushResponse>>()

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
            push(deviceId, clientToken, edits, null)

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
        ): PushResponse {
            beforePush?.invoke()
            val sent = Push(clientToken, edits, hiddenLock)
            pushes += sent
            calls += "push $clientToken"
            failPushes.removeFirstOrNull()?.let { throw SyncRemoteException(it) }
            if (pushes.size == failPush) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            val receipt = receipts[clientToken]
            if (capped && receipt == null) {
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 40_000, throttled = true)
            }
            allowance?.let { left ->
                if (receipt == null) {
                    if (edits.size > left) {
                        throw SyncRemoteException(
                            RemoteFailure.UNAVAILABLE, "Words nobody reads", retryAfterSeconds = (edits.size - left) * CHANGE_SECONDS, throttled = true,
                        )
                    }
                    allowance = left - edits.size
                }
            }
            if (receipt != null && receipt.first != sent) throw SyncRemoteException(RemoteFailure.TOKEN_MISMATCH)
            // A malformed lock costs the whole push, as on the service.
            if (receipt == null && hiddenLock != null && !hiddenLock.lock.isValid) throw SyncRemoteException(RemoteFailure.INVALID)
            // A push answered before is answered the same way again, whatever has changed since.
            if (receipt == null && edits.any { unreadable(it.edit) }) {
                throw SyncRemoteException(RemoteFailure.INVALID, unreadable = named(edits))
            }
            val now = clock()
            val response = receipt?.second
                ?: PushResponse(
                    edits.map { apply(it, now) }, now,
                    hiddenLock?.takeUnless { ignoreLocks }?.let { applyLock(it, now) },
                ).also { receipts[clientToken] = sent to it }
            if (loseNextPushAnswer) {
                loseNextPushAnswer = false
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            }
            return response
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            beforePull?.invoke()
            calls += "pull"
            refusePull?.let { refusePull = null; throw it }
            if (++pulls == failPull) throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            val head = seq
            val (from, fullFrom) = if (cursor == null) 0L to head else parse(cursor, head)
            val waiting = records.values.filter { it.seq in (from + 1)..head }.sortedBy { it.seq }
            val changes = waiting.take(minOf(limit, pageSize))
            val next = if (changes.size < waiting.size) changes.last().seq else head
            val unfinished = fullFrom?.takeIf { next != head }
            // The lock comes with the page whose range holds its place in the sequence.
            val held = lock?.takeIf { !ignoreLocks && it.seq in (from + 1)..next }
            return PullResponse(changes, "c1.$epoch.$next" + (unfinished?.let { ".$it" } ?: ""), next == head, clock(), held)
        }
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
                    val detail = refuseFile(file)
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

    private fun SyncRecord.at(seq: Long, hlc: Hlc): SyncRecord = when (this) {
        is SyncRecord.Novel -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Category -> copy(seq = seq, hlc = hlc)
        is SyncRecord.ChapterState -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Resume -> copy(seq = seq, hlc = hlc)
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
