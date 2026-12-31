package io.grimoire.app.data.sync

import io.grimoire.reading.Reason
import io.grimoire.reading.sync.EARLIEST_FIRST_READ
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncTransaction
import io.grimoire.reading.sync.decodeHeldChapter
import io.grimoire.reading.sync.encodeHeldChapter
import io.grimoire.reading.sync.splitChapterMarks
import java.util.UUID

/** Lives for one database transaction. Never change a push whose outcome is unknown. */
internal class ChapterOutbox(private val sql: SyncSql, private val sync: SyncTransaction) {
    private val available by lazy { sql.hasChapterProtection() }
    private val records = SyncRecords(sql)
    private val books = object : LinkedHashMap<Long, ExchangeBook>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ExchangeBook>?) = size > 8
    }
    private val localIds by lazy {
        sql.query("SELECT id,sourceId,url FROM novels") { row ->
            val url = row.text(2)!!
            LibraryMirror.wireSource(row.long(1)!!, url)?.let { SyncIds.novelId(it, url) to row.long(0)!! }
        }.filterNotNull().toMap()
    }

    // A pull transaction can interleave records from many books. Group their lookups by
    // book without changing record order. Keep the small cache for whole-library scans.
    private val pulled = mutableMapOf<Long, ExchangeBook>()
    fun pullBook(local: Long): ExchangeBook? = pulled[local] ?: book(local)?.also { pulled[local] = it }

    fun book(local: Long): ExchangeBook? {
        if (!available) return null
        return pulled[local] ?: books[local] ?: ExchangeBook.read(sql, local)?.also { books[local] = it }
    }

    private fun find(id: String): ExchangeBook? {
        val novel = records.novel(id)
        val local = if (novel == null) localIds[id] else sql.query(
            "SELECT id FROM novels WHERE sourceId=? AND url=?",
            listOf(LibraryMirror.localSource(novel.sourceId, novel.novelUrl), novel.novelUrl),
        ) { it.long(0)!! }.singleOrNull()
        return local?.let(::book)?.takeIf { it.wireId == id }
    }

    private val byWire = mutableMapOf<String, ExchangeBook?>()

    suspend fun check(entries: List<QueuedEdit>): Boolean {
        if (!available || entries.isEmpty()) return false
        val account = sync.state()?.account ?: return false
        var changed = false
        for (entry in entries) {
            if (entry.batch != null) continue
            val edit = entry.edit
            val id = when (edit) {
                is SyncEdit.PutChapterMarks -> edit.novelId
                is SyncEdit.PutChapterState -> edit.novelId
                is SyncEdit.PutResume -> edit.novelId
                else -> continue
            }
            val book = byWire.getOrPut(id) { find(id) }
            if (book?.imported == true) continue
            fun reason(url: String): Reason? = when {
                book == null -> Reason.NO_OWNER
                book.detached(url, entry.hlc) -> Reason.DISPLACED
                edit is SyncEdit.PutResume -> book.blocked(url)
                else -> book.queuedMark(url)
            }
            fun save(url: String, why: Reason, member: QueuedEdit) {
                val owner = book?.owner(url)?.tie.takeUnless { why == Reason.DISPLACED }
                sql.execute("INSERT INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,chapterId,kind,reason,account,privateValue,payload) " +
                    "VALUES(?,?,?,?,?,?,'OUT',?,?,0,?)", listOf(
                    UUID.randomUUID().toString(), book?.source ?: 0L, book?.url ?: id, url, book?.localId, owner,
                    why.name, account, member.encodeHeldChapter(),
                ))
            }
            if (edit is SyncEdit.PutChapterMarks) {
                val blocked = mutableMapOf<Int, Reason>()
                for ((i, mark) in edit.chapters.withIndex()) reason(mark.chapterUrl)?.let { blocked[i] = it }
                if (blocked.isEmpty()) continue
                val rest = entry.splitChapterMarks(blocked.keys) { i, part ->
                    save(edit.chapters[i].chapterUrl, blocked.getValue(i), part)
                }
                if (rest == null) sync.dequeue(listOf(entry.position)) else sync.replace(rest)
            } else {
                val url = when (edit) {
                    is SyncEdit.PutChapterState -> edit.chapterUrl
                    is SyncEdit.PutResume -> book?.address(edit.chapterId) ?: records.chapterState(edit.chapterId)?.chapterUrl.orEmpty()
                    else -> continue
                }
                val why = if (edit is SyncEdit.PutChapterState && SyncIds.chapterId(id, url) != edit.chapterId) Reason.INVALID
                    else reason(url) ?: continue
                save(url, why, entry)
                sync.dequeue(listOf(entry.position))
            }
            changed = true
        }
        return changed
    }

    /** The records table owns incoming values. Keep a pointer only when the same row can qualify later. */
    fun remember(book: ExchangeBook, url: String, resume: Boolean) {
        val owner = book.owner(url) ?: return
        val key = if (resume) "resume" else "mark"
        if (book.ledger.urls[url]?.permanent != null) return
        sql.execute("INSERT OR REPLACE INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,chapterId,kind,reason,account,privateValue,payload) " +
            "SELECT ?,?,?,?,?,?,'IN',?,account,0,? FROM sync_state WHERE id=1",
            listOf("$key:${book.localId}:${owner.tie}", book.source, book.url, url, book.localId, owner.tie,
                (book.blocked(url) ?: Reason.LABEL).name, key))
    }

    /**
     * Whether something was opened in the novel after [at], also without a claim, as reopening the
     * account's own chapter is: the mirror notes each opening that had its say.
     */
    private fun openedAfter(novelId: String, at: Long): Boolean =
        sql.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='sync_openings'") { true }.isNotEmpty() &&
            sql.query("SELECT 1 FROM sync_openings WHERE novelId=? AND settled>?", listOf(novelId, at)) { true }.isNotEmpty()

    private data class Hold(val id: Long, val novel: Long, val chapter: Long, val url: String, val payload: String)

    suspend fun release(show: suspend (SyncRecord) -> Unit) {
        if (!available) return
        val state = sync.state() ?: return
        fun pending(kind: String) = sql.query(
            "SELECT id,novelId,chapterId,url,payload FROM chapter_holds WHERE account=? AND kind=? " +
                "AND reason IN ('VERIFY','LABEL') AND chapterId IS NOT NULL ORDER BY id",
            listOf(state.account, kind),
        ) { Hold(it.long(0)!!, it.long(1)!!, it.long(2)!!, it.text(3)!!, it.text(4)!!) }
        fun drop(row: Hold) = sql.execute("DELETE FROM chapter_holds WHERE id=?", listOf(row.id))
        for ((novel, rows) in pending("OUT").groupBy { it.novel }) {
            val book = book(novel) ?: continue
            val id = book.wireId ?: continue
            val ready = rows.mapNotNull { row ->
                if (book.owner(row.url)?.tie != row.chapter || book.ledger.urls[row.url]?.permanent != null) {
                    // Keep the old value for this account, but never retry it against a new row.
                    sql.execute("UPDATE chapter_holds SET reason='DISPLACED' WHERE id=?", listOf(row.id))
                    return@mapNotNull null
                }
                if (book.blocked(row.url, expected = row.chapter) != null) return@mapNotNull null
                val entry = decodeHeldChapter(row.payload)
                if (entry.requestEpoch != null && entry.requestEpoch != (state.currentEpoch() ?: "")) {
                    drop(row)
                    return@mapNotNull null
                }
                row to entry
            }
            if (ready.isEmpty()) continue
            val urls = ready.mapTo(HashSet()) { it.first.url }
            val queued = records.queuedChapters(id, urls).toMutableList()
            val resumes = mutableListOf<Hlc>()
            for ((_, entry) in ready) {
                val edit = entry.edit
                if (edit is SyncEdit.PutResume) resumes.add(entry.hlc)
                else queued.add(entry.single() to entry.hlc)
            }
            val newer = queued.groupBy { it.first.chapterUrl }
            val acknowledged = records.chapterStatesByIds(urls.map { SyncIds.chapterId(id, it) })
            for ((row, entry) in ready) {
                val edit = entry.edit
                val stamp = entry.hlc
                if (book.detached(row.url, stamp)) {
                    sql.execute("UPDATE chapter_holds SET reason='DISPLACED' WHERE id=?", listOf(row.id))
                    continue
                }
                val sending = if (edit is SyncEdit.PutResume) {
                    val stored = records.resume(id)
                    entry.takeUnless {
                        edit.novelId != id || edit.chapterId != SyncIds.chapterId(id, row.url) ||
                            stored != null && stored.hlc >= stamp || resumes.any { it > stamp } ||
                            sync.queuedFor(edit.target, 0).any { it.hlc >= stamp } ||
                            openedAfter(id, entry.queuedWallMillis ?: Long.MAX_VALUE) ||
                            sql.query("SELECT 1 FROM sync_changes WHERE kind='resume' AND localId=? AND at>? LIMIT 1",
                                listOf(novel, entry.queuedWallMillis ?: Long.MAX_VALUE)) { true }.isNotEmpty()
                    }
                } else {
                    val single = entry.single()
                    if (single.novelId != id || single.chapterUrl != row.url) continue
                    val remote = acknowledged[single.chapterId]?.takeIf(book::accepts)
                    val others = newer[row.url].orEmpty().filter { it.second > stamp }.map { it.first }
                    // Collection follows this step. Include newer taps and scrolls still in the change log.
                    val since = entry.queuedWallMillis ?: stamp.wallMillis
                    val pending = sql.query(
                        "SELECT field FROM sync_changes WHERE kind='chapter' AND localId=? AND at>=?",
                        listOf(row.chapter, since),
                    ) { it.text(0) }
                    val opposing = sql.query(
                        "SELECT c.read FROM chapters c LEFT JOIN read_requests r ON c.id=r.chapterId " +
                            "WHERE c.id=? AND COALESCE(r.onlyHere,0)=0 AND (r.at>=? OR ?)",
                        listOf(row.chapter, since, if (LibraryMirror.READ in pending) 1L else 0L),
                    ) { it.long(0) == 1L }.singleOrNull()
                    entry.remaining(remote, others, opposing, LibraryMirror.PROGRESS in pending)
                }
                if (sending != null) {
                    val added = sync.enqueue(sending.edit, stamp, sending.notBefore, sending.queuedWallMillis,
                        sending.requestEpoch, sending.unchangedIndices)
                    sync.replace(sending.copy(position = added.position))
                }
                drop(row)
            }
        }
        for (row in pending("IN")) {
            val book = book(row.novel)
            if (book == null || book.owner(row.url)?.tie != row.chapter) {
                drop(row)
                continue
            }
            val id = book.wireId ?: continue
            val record = if (row.payload == "resume") {
                records.resume(id)?.takeIf { it.chapterId == SyncIds.chapterId(id, row.url) }
            } else records.chapterState(SyncIds.chapterId(id, row.url))
            when (record) {
                is SyncRecord.ChapterState -> if (!book.accepts(record)) continue
                is SyncRecord.Resume -> if (!book.accepts(record)) continue
                else -> Unit
            }
            drop(row)
            if (record != null) show(record)
        }
    }
}

private fun QueuedEdit.single(): SyncEdit.PutChapterState = when (val value = edit) {
    is SyncEdit.PutChapterMarks -> value.asSingle(value.chapters.single())
    else -> value as SyncEdit.PutChapterState
}

/** A newer mark does not supersede a place or an earlier first-read date. */
private fun QueuedEdit.remaining(
    remote: SyncRecord.ChapterState?, later: List<SyncEdit.PutChapterState>, opposing: Boolean?, moved: Boolean,
): QueuedEdit? {
    val original = single()
    val newer = remote != null && remote.hlc >= hlc
    val mark = original.read?.takeUnless { newer || later.any { it.read != null } || opposing != null && opposing != it.read }
    val place = original.progress?.takeUnless { moved || newer && remote?.progress != null || later.any { it.progress != null } }
    val date = original.firstReadAt?.takeIf { at ->
        at in EARLIEST_FIRST_READ..hlc.wallMillis && (remote?.firstReadAt ?: Long.MAX_VALUE) > at &&
            later.none { (it.firstReadAt ?: Long.MAX_VALUE) <= at }
    }
    val labelOnly = original.read == null && original.progress == null && original.firstReadAt == null
    if (mark == null && place == null && date == null && (!labelOnly || newer || later.isNotEmpty())) return null
    val list = edit as? SyncEdit.PutChapterMarks
    if (list != null && mark != null) return copy(edit = list.copy(firstReadAt = date))
    return copy(edit = original.copy(read = mark, progress = place, firstReadAt = date),
        requestEpoch = requestEpoch.takeIf { mark != null }, unchangedIndices = unchangedIndices.takeIf { mark != null })
}
