package io.grimoire.app.data.sync

import io.grimoire.app.data.book.chapterNamed
import io.grimoire.app.data.book.documentOf
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.book.isEarlierTitleOf
import io.grimoire.app.data.book.isTitleOf
import io.grimoire.app.data.book.sourceChapterPlace
import io.grimoire.app.data.book.splitTitles
import io.grimoire.app.data.book.syncedChapterUrl
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.encodeHlc

/**
 * An earlier version gave a chapter of a source EPUB only its position in the file for an address, and another device can
 * have another edition, with another chapter there. A record that names a chapter this device never had there is about
 * that one: it is not applied here, and does not count for Continue.
 *
 * Once the chapters of a book have their lasting addresses, what comes under an old number is read by the lists that were
 * saved then ([chapterAt]). For one transaction.
 */
internal class SourceChapters(private val sql: SyncSql) {
    /**
     * When the reader last marked a chapter read or unread, when they were last at a place in it, and the address it
     * had when sync last held that. A chapter that gets another address is not read or unread by that: what it says
     * there counts from these times. No [mark] where nobody ever read the chapter: that it is unread is no decision.
     */
    class Decision(val mark: Hlc?, val place: Hlc?, val url: String) {
        override fun toString() = "$DECIDED${mark?.let(::encodeHlc) ?: "-"} ${place?.let(::encodeHlc) ?: "-"} $url"

        fun with(later: Decision) = Decision(Hlc.newest(mark, later.mark), Hlc.newest(place, later.place), url)
    }

    /** See [heard]: when the record of a chapter went from finished to unread, and when from a place in it to its start. */
    private class TakenBack(val unread: Hlc?, val start: Hlc?)

    private class Known(
        val row: Long, val url: String, val name: String, val titles: List<String>, val others: Set<String>,
        val decision: Decision?,
        /** Stored by an earlier version, and nothing was noted of its text yet. */
        val earlier: Boolean,
    ) {
        /** What was just written of it. The other chapters of the book are not read again for that: there can be thousands. */
        fun with(titles: List<String> = this.titles, others: Set<String> = this.others) =
            Known(row, url, name, titles, others, decisionIn(others.toList()), earlier)
    }

    private val present by lazy { sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'source_chapter_identities'") { true }.isNotEmpty() }
    private val novels = HashMap<Long, MutableMap<Long, Known>>()
    private val ids = HashMap<Long, Map<String, Long>>()
    private val moved = HashMap<Long, Moved?>()
    private val documents = HashMap<Long, Map<String, String>>()
    private val writers by lazy { NumberWriters(sql) }
    private val doubted by lazy {
        if (!hasNumbers) HashSet() else sql.query("SELECT chapterId FROM numbered_marks WHERE chapterId IN " +
            "(SELECT id FROM chapters WHERE novelId IN (SELECT novelId FROM epub_numbers))") { it.long(0)!! }.toHashSet()
    }
    private val takenBack: HashMap<String, TakenBack> by lazy {
        if (sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$TAKEN_BACK'") { true }.isEmpty()) HashMap() else
            sql.query("SELECT chapterId, unread, start FROM $TAKEN_BACK") {
                it.text(0)!! to TakenBack(it.text(1)?.let(::decodeHlc), it.text(2)?.let(::decodeHlc))
            }.toMap(HashMap())
    }
    private val hasNumbers by lazy { sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'epub_numbers'") { true }.isNotEmpty() }

    /** A book whose chapters left the numbers of earlier versions, or an import, whose addresses always name the file. */
    private class Moved(val url: String, val numbers: EpubNumbers?)

    private fun of(novel: Long): Map<Long, Known> = if (!present) emptyMap() else novels.getOrPut(novel) {
        sql.query(
            "SELECT k.chapterId, c.url, c.name, k.titles, k.others, k.text = '' AND k.pictures = '' FROM source_chapter_identities k " +
                "JOIN chapters c ON c.id = k.chapterId WHERE c.novelId = ?", listOf(novel),
        ) {
            val others = splitTitles(it.text(4)!!)
            Known(it.long(0)!!, it.text(1)!!, it.text(2)!!, splitTitles(it.text(3)!!), others.toSet(), decisionIn(others), it.long(5) == 1L)
        }.associateByTo(HashMap()) { it.row }
    }

    private fun keep(novel: Long, known: Known) {
        novels[novel]?.put(known.row, known)
    }

    fun has(novel: Long, chapter: Long): Boolean = chapter in of(novel)

    fun decision(novel: Long, chapter: Long): Decision? = of(novel)[chapter]?.decision

    /** Keeps what is known of the last [decision] about this chapter: the later mark, and the later place. */
    fun decided(novel: Long, chapter: Long, decision: Decision) {
        val known = of(novel)[chapter] ?: return
        val line = (known.decision?.with(decision) ?: decision).toString()
        if (line in known.others || decision.mark == null && decision.place == null) return
        val lines = known.others.filterNot { it.startsWith(DECIDED) } + line
        sql.execute("UPDATE source_chapter_identities SET others = ? WHERE chapterId = ?", listOf(lines.joinToString("\n"), chapter))
        keep(novel, known.with(others = lines.toSet()))
    }

    /**
     * "Unread" without a first-read date, or the start of a chapter as its place, is also what a record says of a chapter
     * nobody read. It is what a reader did where the [previous] record had the chapter finished, or another place in it.
     * The [record] alone does not show that later, so it is noted here, until the chapter is finished or read on again.
     */
    fun heard(record: SyncRecord.ChapterState, previous: SyncRecord.ChapterState?) {
        // At an old number another edition can have another chapter.
        val another = previous != null && !hasLastingAddress(record.chapterUrl) && previous.chapterTitle != null &&
            record.chapterTitle != null && previous.chapterTitle != record.chapterTitle
        fun since(before: Hlc?, now: Boolean, changed: Boolean) = if (!now || another) null else if (changed) record.hlc else before
        val before = takenBack[record.chapterId]
        val unread = since(before?.unread, !record.read && record.firstReadAt == null, previous?.read == true)
        val start = since(before?.start, !record.read && record.progress?.fraction == 0.0, (previous?.progress?.fraction ?: 0.0) > 0.0)
        if (unread == before?.unread && start == before?.start) return
        forgetHeard(record.chapterId)
        if (unread == null && start == null) return
        sql.execute("INSERT INTO $TAKEN_BACK (chapterId, unread, start) VALUES (?, ?, ?)", listOf(record.chapterId, unread?.let(::encodeHlc), start?.let(::encodeHlc)))
        takenBack[record.chapterId] = TakenBack(unread, start)
    }

    /** The account has this record no longer. */
    fun forgetHeard(chapterId: String) {
        if (takenBack.remove(chapterId) != null) sql.execute("DELETE FROM $TAKEN_BACK WHERE chapterId = ?", listOf(chapterId))
    }

    /** When the chapter of [record] was marked as it says, or null where nobody ever read it: that it is unread is no decision then. */
    fun markOf(record: SyncRecord.ChapterState): Hlc? =
        if (record.read || record.firstReadAt != null) record.hlc else takenBack[record.chapterId]?.unread

    /** Whether the reader was at the place in [record]. At the start of a chapter only where they went back there. */
    fun hasPlace(record: SyncRecord.ChapterState): Boolean = record.progress?.let {
        it.fraction > 0.0 || !record.read && (markOf(record) != null || takenBack[record.chapterId]?.start != null)
    } == true

    fun decisionOf(record: SyncRecord.ChapterState) = Decision(markOf(record), record.hlc.takeIf { hasPlace(record) }, record.chapterUrl)

    /** Whether the [novel] is a source EPUB here. */
    fun has(novel: Long): Boolean = of(novel).isNotEmpty()

    private fun moved(novel: Long): Moved? = moved.getOrPut(novel) {
        val url = sql.query("SELECT url FROM novels WHERE id = ?", listOf(novel)) { it.text(0)!! }.firstOrNull() ?: return@getOrPut null
        val numbers = if (hasNumbers) savedNumbers(sql, novel) else null
        if (numbers != null || hasLastingAddress(url)) Moved(url, numbers) else null
    }

    /** Whether the chapters of the [novel] have their lasting addresses: it moved, or is an import. */
    fun hasLastingAddresses(novel: Long): Boolean = moved(novel) != null

    /** Whether the chapters of the [novel] left the numbers of earlier versions. */
    fun hasMoved(novel: Long): Boolean = moved(novel)?.numbers != null

    /**
     * Whether [url] is an address that earlier versions gave a chapter of the [novel], and no chapter has now: an old
     * number, or the link of an import written another way. What comes under it is read by [chapterAt].
     */
    fun isEarlier(novel: Long, url: String): Boolean {
        val book = moved(novel) ?: return false
        return if (book.numbers != null) sourceChapterPlace(book.url, url) != null else url !in documents(novel) && documents(novel)[documentOf(url)] != null
    }

    /** By document, the address of the only chapter in it, and by each address that address. */
    private fun documents(novel: Long): Map<String, String> = documents.getOrPut(novel) {
        val urls = sql.query("SELECT url FROM chapters WHERE novelId = ?", listOf(novel)) { it.text(0)!! }
        urls.groupBy(::documentOf).filterValues { it.size == 1 }.mapValues { it.value.single() } + urls.associateWith { it }
    }

    /**
     * The address of the chapter here that something under such an [earlier address][isEarlier] is about, or null when that
     * is in doubt or in no list. The two apps numbered an EPUB differently: [hlc] says whose number it is, or [writer].
     */
    fun chapterAt(novel: Long, url: String, title: String?, hlc: Hlc?, writer: NumberingApp? = hlc?.let { writers.of(it.deviceId) }): String? {
        val book = moved(novel) ?: return null
        if (book.numbers == null) return documents(novel)[documentOf(url)]
        return sourceChapterPlace(book.url, url)?.let { book.numbers.chapterAt(it, title, writer) }
    }

    /** The same for a [record] of the account. When only the app that made it could say more, the account is asked which one that was. */
    fun chapterOf(novel: Long, record: SyncRecord.ChapterState): String? =
        chapterAt(novel, record.chapterUrl, record.chapterTitle, record.hlc) ?: null.also { if (hasMoved(novel)) writers.ask(record.hlc.deviceId) }

    /** The old number by which [resume] names a chapter of the [novel], as an address. */
    private fun numberIn(novel: Long, resume: SyncRecord.Resume): String? =
        moved(novel)?.let { book -> book.numbers?.numberOf(resume.chapterId, resume.novelId, book.url)?.let { "${book.url}/$it" } }

    /** Whether [resume] names a chapter by an old number. As it comes from [here], that number is in doubt, or no chapter now. */
    fun isNumbered(novel: Long, resume: SyncRecord.Resume): Boolean = numberIn(novel, resume) != null

    /**
     * Whether [resume] names a chapter by an old number that is in doubt, and the account can still say which app made it.
     * It is asked as for [chapterOf].
     */
    fun awaits(novel: Long, resume: SyncRecord.Resume): Boolean {
        val url = numberIn(novel, resume) ?: return false
        return chapterAt(novel, url, resume.chapterTitle, resume.hlc) == null && writers.ask(resume.hlc.deviceId)
    }

    /**
     * Where the account resumes the [novel], as a chapter here: a device with an earlier version says it by an old number.
     * When it is in doubt which chapter that is, only a title that no other has says more.
     */
    fun here(novel: Long, resume: SyncRecord.Resume): SyncRecord.Resume {
        val book = moved(novel) ?: return resume
        val url = if (book.numbers != null) numberIn(novel, resume) else {
            sql.query("SELECT chapterUrl FROM sync_chapter_states WHERE id = ?", listOf(resume.chapterId)) { it.text(0)!! }.firstOrNull()
        }
        if (url == null || !isEarlier(novel, url)) return resume
        val now = chapterAt(novel, url, resume.chapterTitle, resume.hlc) ?: named(novel, resume.chapterTitle) ?: return resume
        return resume.copy(chapterId = SyncIds.chapterId(resume.novelId, now), anchor = null)
    }

    /**
     * Whether the mark or place of the [chapter] came under an old number and may have been meant for another one. It stays
     * on this device until the reader does something to the chapter.
     */
    fun isDoubted(chapter: Long): Boolean = chapter in doubted

    /** Something that is about this very chapter came. */
    fun endDoubt(chapter: Long) {
        if (doubted.remove(chapter)) sql.execute("DELETE FROM numbered_marks WHERE chapterId = ?", listOf(chapter))
    }

    /** Forgets what is known of the last decision about the chapter: the account took it back. */
    fun undecided(novel: Long, chapter: Long) {
        val known = of(novel)[chapter]?.takeIf { it.decision != null } ?: return
        val lines = known.others.filterNot { it.startsWith(DECIDED) }
        sql.execute("UPDATE source_chapter_identities SET others = ? WHERE chapterId = ?", listOf(lines.joinToString("\n"), chapter))
        keep(novel, known.with(others = lines.toSet()))
    }

    /** Whether what has this [title] and stamp, at the address of [chapter], is about another chapter. */
    fun isOfAnother(novel: Long, chapter: Long, title: String?, hlc: Hlc?): Boolean = of(novel)[chapter]?.isOther(novel, title, hlc) == true

    /**
     * The same for a chapter [chapterId] of sync. In a book whose chapters are known here, one that is not among them
     * is another edition's too.
     */
    fun isOfAnother(novel: Long, novelId: String, chapterId: String, title: String?, hlc: Hlc?): Boolean {
        if (of(novel).isEmpty()) return false
        val here = ids.getOrPut(novel) {
            sql.query("SELECT url, id FROM chapters WHERE novelId = ?", listOf(novel)) { it.text(0)!! to it.long(1)!! }
                .filter { syncedChapterUrl(it.first) != null }.associate { (url, row) -> SyncIds.chapterId(novelId, url) to row }
        }[chapterId] ?: return true
        return isOfAnother(novel, here, title, hlc)
    }

    /** True once for a chapter and edition: what was read of it is sent another time then, and no more. */
    fun sendsAgain(chapter: Long): Boolean {
        val first = sql.query("SELECT 1 FROM source_chapter_identities WHERE chapterId = ? AND instr(others, '$SENT_AGAIN') = 0", listOf(chapter)) { true }
        if (first.isEmpty()) return false
        sql.execute("UPDATE source_chapter_identities SET others = others || char(10) || '$SENT_AGAIN' WHERE chapterId = ?", listOf(chapter))
        return true
    }

    /**
     * The one chapter here that has this [title], when the title is more than a number. Continue may open it where a
     * record of another edition has it at another address. No mark or place goes by it.
     */
    fun named(novel: Long, title: String?): String? {
        val listed = of(novel).values.filter { syncedChapterUrl(it.url) != null }
        return title?.let { chapterNamed(listed.map { chapter -> chapter.titles + chapter.name }, it) }?.let { listed[it].url }
    }

    private fun Known.isOther(novel: Long, title: String?, hlc: Hlc?): Boolean {
        // Such an address names the file too, and in it no other chapter.
        if (hasLastingAddress(url)) return false
        if (hlc != null && others.isNotEmpty() && encodeHlc(hlc) in others) return true
        if (title == null || isTitleOf(titles + name, title)) return false
        if (!earlier || !isEarlierTitleOf(name, pages(), title)) return true
        // Its text is not read again for the next record.
        sql.execute("UPDATE source_chapter_identities SET titles = titles || char(10) || ? WHERE chapterId = ?", listOf(title.replace('\n', ' '), row))
        keep(novel, with(titles = titles + title.replace('\n', ' ')))
        return false
    }

    private fun Known.pages() = sql.query("SELECT content, contentVersion FROM chapter_content WHERE chapterId = ?", listOf(row)) {
        decodeChapterContent(StoredChapterContent(it.text(0)!!, it.long(1)!!.toInt()))
    }.firstOrNull()

    companion object {
        /** A line among the stamps of [SourceChapterEntity.others][io.grimoire.app.data.local.entity.SourceChapterEntity.others]. */
        const val SENT_AGAIN = "sent again"
        private const val DECIDED = "decided "

        fun decisionIn(lines: List<String>): Decision? = lines.firstOrNull { it.startsWith(DECIDED) }?.removePrefix(DECIDED)
            ?.split(' ', limit = 3)?.let { (mark, place, url) -> Decision(stamp(mark), stamp(place), url) }

        /** The library goes to another account: when these were decided is known from History and the first reads, as anywhere else. */
        fun forgetDecisions(sql: SyncSql) {
            if (sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'source_chapter_identities'") { true }.isEmpty()) return
            val rows = sql.query("SELECT chapterId, others FROM source_chapter_identities WHERE instr(others, '$DECIDED') > 0") { it.long(0)!! to it.text(1)!! }
            for ((chapter, others) in rows) sql.execute(
                "UPDATE source_chapter_identities SET others = ? WHERE chapterId = ?",
                listOf(others.split('\n').filterNot { it.startsWith(DECIDED) }.joinToString("\n"), chapter),
            )
        }

        private fun stamp(text: String) = text.takeIf { it != "-" }?.let(::decodeHlc)

        /** See [heard]. By the sync id of the chapter. */
        const val TAKEN_BACK = "sync_taken_back"
        const val TAKEN_BACK_TABLE = "CREATE TABLE IF NOT EXISTS $TAKEN_BACK (chapterId TEXT PRIMARY KEY NOT NULL, unread TEXT, start TEXT)"
    }
}
