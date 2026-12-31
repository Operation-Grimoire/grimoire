package io.grimoire.app.data.library

import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote

/**
 * An account that holds what it is sent, as far as leaving and entering the library goes: a
 * membership choice made without having seen a newer one loses, the way the service judges it.
 */
internal class StandInService : SyncRemote {
    private val records = LinkedHashMap<RecordRef, SyncRecord>()
    private var seq = 0L

    /** Runs once, after an edit left the device and before its answer. */
    var whilePushing: (() -> Unit)? = null

    fun novel(url: String): SyncRecord.Novel? =
        records.values.filterIsInstance<SyncRecord.Novel>().firstOrNull { it.novelUrl == url }

    fun chapterStates() = records.values.filterIsInstance<SyncRecord.ChapterState>()

    /** Each chapter's id, address and read mark. */
    fun chapters(): List<List<Any?>> = chapterStates()
        .map { listOf(it.chapterId, it.chapterUrl, it.read, it.firstReadAt) }

    override suspend fun register(deviceId: String, device: SyncDevice) = Unit

    override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
        val results = edits.map { EditResult.Accepted(EditResult.Outcome.APPLIED, answer(it)) }
        whilePushing?.let { whilePushing = null; it() }
        return PushResponse(results, System.currentTimeMillis())
    }

    private fun answer(stamped: StampedEdit): SyncRecord {
        val hlc = stamped.hlc
        val record = when (val edit = stamped.edit) {
            is SyncEdit.PutNovel -> {
                val old = records[edit.target] as? SyncRecord.Novel
                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                val choice = edit.membership?.takeIf { it.baseRevision >= old.membershipRevision && it.inLibrary != old.inLibrary }
                old.copy(
                    inLibrary = choice?.inLibrary ?: old.inLibrary,
                    membershipRevision = old.membershipRevision + if (choice != null) 1 else 0,
                    snapshot = edit.snapshot ?: old.snapshot,
                    overrides = edit.overrides ?: old.overrides,
                    categoryId = if (edit.category == null) old.categoryId else (edit.category as? Choice.Set)?.value,
                    rating = if (edit.rating == null) old.rating else (edit.rating as? Choice.Set)?.value,
                    seq = ++seq, hlc = hlc,
                )
            }
            is SyncEdit.PutCategory -> SyncRecord.Category(
                edit.categoryId, edit.name.orEmpty(), edit.order ?: 0, edit.hidden ?: false, ++seq, hlc,
            )
            is SyncEdit.PutChapterState -> {
                val old = records[edit.target] as? SyncRecord.ChapterState
                SyncRecord.ChapterState(
                    edit.chapterId, edit.novelId, edit.chapterUrl, edit.read?.read ?: old?.read ?: false,
                    edit.firstReadAt ?: old?.firstReadAt, edit.progress ?: old?.progress,
                    ++seq, hlc, edit.chapterTitle, edit.chapterNumber,
                )
            }
            is SyncEdit.PutResume ->
                SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc, edit.chapterTitle, edit.chapterNumber)
            is SyncEdit.DeleteCategory -> SyncRecord.Deleted(edit.target, ++seq, hlc)
            is SyncEdit.PutRepo -> SyncRecord.Repo(
                edit.repoId, edit.added != false, edit.name, edit.android, edit.desktop, ++seq, hlc,
            )
            is SyncEdit.PutSource -> SyncRecord.Source(
                edit.sourceId, edit.packageName, edit.installed, ++seq, hlc, edit.repoId, edit.name, edit.lang,
            )
            is SyncEdit.PutChapterMarks -> error("PutChapterMarks is sent as chapterMarks, not a single edit")
        }
        records[record.ref] = record
        return record
    }

    override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
        val after = cursor?.toLong() ?: 0
        val changes = records.values.filter { it.seq > after }.sortedBy { it.seq }
        return PullResponse(changes, (changes.lastOrNull()?.seq ?: after).toString(), true, System.currentTimeMillis())
    }
}
