package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.Direction
import io.grimoire.reading.Evidence
import io.grimoire.reading.Fact
import io.grimoire.reading.Label
import io.grimoire.reading.Ledger
import io.grimoire.reading.Outcome
import io.grimoire.reading.Reason
import io.grimoire.reading.Row
import io.grimoire.reading.checkLinks
import io.grimoire.reading.decideSync
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.encodeHlc

/** One snapshot per book in a transaction. Count every owner before selecting marks or places. */
internal class ExchangeBook private constructor(
    val localId: Long,
    val source: Long,
    val url: String,
    val ledger: Ledger,
    rows: List<Row>,
    val imported: Boolean,
    private val detached: Map<String, Set<String>> = emptyMap(),
) {
    val wireId = LibraryMirror.wireSource(source, url)?.let { SyncIds.novelId(it, url) }
    private val owners = rows.groupBy { it.url }
    private val byId by lazy {
        owners.keys.associateBy { SyncIds.chapterId(requireNotNull(wireId), it) }
    }

    fun address(chapterId: String) = byId[chapterId]
    fun owner(address: String) = owners[address]?.singleOrNull()

    fun evidence(
        address: String,
        offer: Label? = null,
        repeated: Boolean = false,
        privateValue: Boolean = false,
        expected: Long? = null,
    ): Evidence {
        val owner = owner(address)
        return Evidence(expected == null || expected == owner?.tie, true, address,
            ledger.urls[address] ?: Fact(), owners[address]?.size ?: 0, repeated, owner, offer, privateValue)
    }

    fun blocked(address: String, offer: Label? = null, expected: Long? = null): Reason? {
        // Source files have their own edition and chapter alias checks.
        if (imported) return null
        val decision = decideSync(if (offer == null) Direction.OUT else Direction.IN,
            evidence(address, offer, expected = expected))
        return decision.reason.takeUnless { decision.outcome == Outcome.ALLOW }
    }

    /** A mark already in the outbox had an owner when the reader made it. */
    fun queuedMark(address: String): Reason? {
        val why = blocked(address)
        return why.takeUnless { it == Reason.NO_OWNER && ledger.urls[address]?.doubted != true }
    }

    fun detached(address: String, stamp: Hlc) = detached[address]?.contains(encodeHlc(stamp)) == true

    fun accepts(record: SyncRecord.ChapterState) = imported || (wireId == record.novelId &&
        record.chapterId == SyncIds.chapterId(record.novelId, record.chapterUrl) &&
        !detached(record.chapterUrl, record.hlc) &&
        // An absence after a replay or an empty pull has no stamp to prove which owner it resets.
        (record.seq != 0L || record.chapterUrl !in detached) &&
        blocked(record.chapterUrl, Label(record.chapterTitle, record.chapterNumber)) == null)

    fun accepts(record: SyncRecord.Resume): Boolean {
        if (imported) return true
        if (wireId != record.novelId) return false
        val address = address(record.chapterId) ?: return false
        return !detached(address, record.hlc) && blocked(address, Label(record.chapterTitle, record.chapterNumber)) == null
    }

    companion object {
        fun read(sql: SyncSql, localId: Long, persist: Boolean = true): ExchangeBook? {
            val (source, url, imported) = sql.query(
                // The file of a source book can be gone. What its chapters are known by stays.
                "SELECT sourceId,url,sourceId=0 OR EXISTS(SELECT 1 FROM novel_files WHERE novelId=n.id) OR EXISTS(SELECT 1 FROM " +
                    "source_chapter_identities k JOIN chapters c ON c.id=k.chapterId WHERE c.novelId=n.id) FROM novels n WHERE id=?",
                listOf(localId),
            ) { Triple(it.long(0)!!, it.text(1)!!, it.long(2) == 1L) }.singleOrNull() ?: return null
            val rows = sql.query("SELECT id,url,name,chapterNumber,locked FROM chapters WHERE novelId=?", listOf(localId)) {
                Row(it.text(1)!!, Label(it.text(2), it.double(3)), it.long(4) != 0L, tie = it.long(0)!!)
            }
            if (imported) return ExchangeBook(localId, source, url, Ledger(), rows, true)
            val key = listOf(source, url)
            val facts = mutableMapOf<String, Fact>()
            var prior = Ledger(facts)
            sql.query("SELECT book,url,everLocked,permanent,doubted,verifying,protectedBook,firstFiltered,retry " +
                "FROM chapter_addresses WHERE sourceId=? AND novelUrl=?", key) {
                if (it.long(0) == 1L) {
                    prior = Ledger(facts, it.long(6) == 1L, it.long(7) == 1L, it.long(8) == 1L)
                } else {
                    facts[it.text(1)!!] = Fact(it.long(2) == 1L, it.text(3)?.let(Reason::valueOf),
                        it.long(4) == 1L, it.long(5) == 1L)
                }
            }
            val next = checkLinks(rows, emptyList(), prior).onRefusal
            if (persist) {
                if (next.protectedBook && !prior.protectedBook) {
                    sql.execute("INSERT OR REPLACE INTO chapter_addresses VALUES (?,?,1,'',0,NULL,0,0,1,?,?)",
                        key + listOf(prior.firstFiltered.bit, prior.retry.bit))
                }
                for ((link, fact) in next.urls) {
                    if (fact == facts[link]) continue
                    sql.execute("INSERT OR REPLACE INTO chapter_addresses VALUES (?,?,0,?,?,?,?,?,0,0,0)",
                        key + listOf(link, fact.everLocked.bit, fact.permanent?.name, fact.doubted.bit, fact.verifying.bit))
                }
            }
            val detached = if (!next.protectedBook) emptyMap() else sql.query(
                "SELECT url,payload FROM chapter_holds WHERE sourceId=? AND novelUrl=? AND kind='DETACHED'", key,
            ) { it.text(0)!! to it.text(1)!! }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
            return ExchangeBook(localId, source, url, next, rows, false, detached)
        }

        private val Boolean.bit get() = if (this) 1L else 0L
    }
}

internal fun SyncSql.hasChapterProtection() =
    query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='chapter_addresses'") { true }.isNotEmpty()

/** A missing chapter can return later. Keep its old label until the site lists the link again. */
internal fun checkReturningChapters(
    sql: SyncSql, book: NovelEntity, ledger: Ledger, removed: List<ChapterEntity>, listed: List<Row>,
) {
    if (sql.query("SELECT 1 FROM sqlite_master WHERE name='sync_state'") { true }.isEmpty()) return
    val account = sql.query("SELECT account FROM sync_state WHERE id=1") { it.text(0) }.singleOrNull() ?: return
    val pending = sql.query(
        "SELECT id,url,payload FROM chapter_holds WHERE novelId=? AND account=? AND kind='MISSING'",
        listOf(book.id, account),
    ) { Triple(it.long(0)!!, it.text(1)!!, it.text(2)!!) }
    if (pending.isEmpty() && removed.isEmpty()) return
    val present = listed.associateBy { it.url }
    val detached = mutableSetOf<String>()
    fun uncertain(url: String) = ledger.urls[url]?.let { it.permanent != null || it.doubted || it.verifying } == true
    for ((id, url, label) in pending) {
        val now = present[url] ?: continue
        if (uncertain(url) || label != "${now.label.number?.toFloat()}:${now.label.title}") detached += url
        sql.execute("DELETE FROM chapter_holds WHERE id=?", listOf(id))
    }
    for (old in removed) {
        if (uncertain(old.url) || old.url in present) {
            detached += old.url
            continue
        }
        sql.execute("INSERT OR REPLACE INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,chapterId,kind,reason,account,privateValue,payload) " +
            "VALUES(?,?,?,?,?,?,'MISSING','NO_OWNER',?,0,?)",
            listOf("missing:${book.id}:${old.url}", book.sourceId, book.url, old.url, book.id, old.id,
                account, "${old.chapterNumber}:${old.name}"))
    }
    detachChapters(sql, book.id, book.sourceId, book.url, detached)
}

/** Bind old claims before a different chapter can take the same address, even while sync is paused. */
internal fun detachChapters(sql: SyncSql, novel: Long, source: Long, url: String, addresses: Set<String>) {
    if (addresses.isEmpty()) return
    if (sql.query("SELECT 1 FROM sqlite_master WHERE name='sync_state'") { true }.isEmpty()) return
    val account = sql.query("SELECT account FROM sync_state WHERE id=1") { it.text(0) }.singleOrNull() ?: return
    val id = SyncIds.novelId(LibraryMirror.wireSource(source, url) ?: return, url)
    val claims = SyncRecords(sql).chapterStamps(id, addresses) { _, _ -> true }
    val mirrored = LibraryMirror.MIRRORED_RESUMES
    if (sql.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", listOf(mirrored)) { true }.isNotEmpty()) {
        val adopted = sql.query("SELECT chapterUrl FROM $mirrored WHERE novelId=?", listOf(novel)) { it.text(0) }.singleOrNull()
        if (adopted in addresses) sql.execute("DELETE FROM $mirrored WHERE novelId=?", listOf(novel))
    }
    for (address in addresses) {
        val chapter = SyncIds.chapterId(id, address)
        for (stamp in claims.getValue(address)) {
            sql.execute("INSERT OR IGNORE INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,kind,reason,account,privateValue,payload) " +
                "VALUES(?,?,?,?,?,'DETACHED','DISPLACED',?,0,?)",
                listOf("detached:$chapter:$stamp", source, url, address, novel, account, stamp))
        }
        // The old history note has only a URL. It must never follow a different row.
        sql.execute("DELETE FROM sync_changes WHERE kind=? AND localId=? AND url=?",
            listOf(LibraryMirror.RESUME, novel, address))
        sql.execute("DELETE FROM sync_removed_places WHERE novelId=? AND chapterUrl=?", listOf(novel, address))
    }
}
