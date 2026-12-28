package io.grimoire.app.data.sync

import io.grimoire.app.data.book.chapterNamed
import io.grimoire.app.data.book.isEarlierTitleOf
import io.grimoire.app.data.book.isTitleOf
import io.grimoire.app.data.book.splitTitles
import io.grimoire.app.data.book.syncedChapterUrl
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.reading.StoredChapterContent
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc
import io.grimoire.reading.sync.encodeHlc

/**
 * The address of a chapter of a source EPUB is only its position in the file, and another device can have another
 * edition, with another chapter there. A record that names a chapter this device never had there is about that one:
 * it is not applied here, and does not count for Continue. For one transaction.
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

        companion object {
            fun of(record: SyncRecord.ChapterState) = Decision(
                record.hlc.takeIf { record.isMarked }, record.hlc.takeIf { (record.progress?.fraction ?: 0.0) > 0.0 }, record.chapterUrl,
            )
        }
    }

    private class Known(
        val row: Long, val url: String, val name: String, val titles: List<String>, val others: Set<String>,
        val decision: Decision?,
        /** Stored by an earlier version, and nothing was noted of its text yet. */
        val earlier: Boolean,
    )

    private val present by lazy { sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'source_chapter_identities'") { true }.isNotEmpty() }
    private val novels = HashMap<Long, Map<Long, Known>>()
    private val ids = HashMap<Long, Map<String, Long>>()
    private val novelsByUrl = HashMap<String, Boolean>()

    private fun of(novel: Long): Map<Long, Known> = if (!present) emptyMap() else novels.getOrPut(novel) {
        sql.query(
            "SELECT k.chapterId, c.url, c.name, k.titles, k.others, k.text = '' AND k.pictures = '' FROM source_chapter_identities k " +
                "JOIN chapters c ON c.id = k.chapterId WHERE c.novelId = ?", listOf(novel),
        ) {
            val others = splitTitles(it.text(4)!!)
            Known(it.long(0)!!, it.text(1)!!, it.text(2)!!, splitTitles(it.text(3)!!), others.toSet(), decisionIn(others), it.long(5) == 1L)
        }.associateBy { it.row }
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
        novels.remove(novel)
    }

    /** Whether a novel at [novelUrl] is a source EPUB here. */
    fun hasNovel(novelUrl: String): Boolean = present && novelsByUrl.getOrPut(novelUrl) {
        sql.query(
            "SELECT 1 FROM novels n JOIN chapters c ON c.novelId = n.id JOIN source_chapter_identities k ON k.chapterId = c.id " +
                "WHERE n.url = ? LIMIT 1", listOf(novelUrl),
        ) { true }.isNotEmpty()
    }

    /** Whether what has this [title] and stamp, at the address of [chapter], is about another chapter. */
    fun isOfAnother(novel: Long, chapter: Long, title: String?, hlc: Hlc?): Boolean = of(novel)[chapter]?.isOther(novel, title, hlc) == true

    /**
     * The same for a chapter [chapterId] of sync. In a book whose chapters are known here, one that is not among them
     * is another edition's too.
     */
    fun isOfAnother(novel: Long, novelId: String, chapterId: String, title: String?, hlc: Hlc?): Boolean {
        val known = of(novel).values.ifEmpty { return false }
        val here = ids.getOrPut(novel) {
            known.filter { syncedChapterUrl(it.url) != null }.associate { SyncIds.chapterId(novelId, it.url) to it.row }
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
        if (hlc != null && others.isNotEmpty() && encodeHlc(hlc) in others) return true
        if (title == null || isTitleOf(titles + name, title)) return false
        if (!earlier || !isEarlierTitleOf(name, pages(), title)) return true
        // Its text is not read again for the next record.
        sql.execute("UPDATE source_chapter_identities SET titles = titles || char(10) || ? WHERE chapterId = ?", listOf(title.replace('\n', ' '), row))
        novels.remove(novel)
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

        private fun stamp(text: String) = text.takeIf { it != "-" }?.let(::decodeHlc)

        /** Whether somebody ever read the chapter. Without that, "unread" is no decision of theirs. */
        val SyncRecord.ChapterState.isMarked get() = read || firstReadAt != null
    }
}
