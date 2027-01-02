package io.grimoire.app.data.book

import io.grimoire.app.data.local.dao.oldPlaceIds
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SourceChapters
import io.grimoire.reading.storage.decodeReadingCheckpoint
import io.grimoire.reading.storage.encodeReadingCheckpoint
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.SyncSql
import java.net.URLDecoder
import java.util.Locale

/** The chapter at [url] of a book as its file has it now, and the [rows] this device has of it: several, when it had more than one address. */
internal class ChapterRows(val url: String, val title: String, val number: Float, val rows: List<ChapterEntity>)

/**
 * Gives chapters of an EPUB other addresses, once, with everything that names a chapter by its address. For one
 * transaction. Sync sends what moved by the notes of its triggers, as of the time the reader did it.
 */
internal class ChapterMove(private val sql: SyncSql, private val novel: NovelEntity) {
    // Only needed when several old addresses refer to the same chapter. Read before joining.
    val oldPlaces by lazy { sql.oldPlaceIds(novel.id) }

    class Moved(
        /** The one row left of each chapter that had one, by the address of the chapter. It still has its old address. */
        val rows: Map<String, ChapterEntity>,
        /** By row, when the reader last did something to a chapter that is at another address now. */
        val decisions: Map<Long, SourceChapters.Decision>,
        /** The same by every row that was moved, before those of one chapter became one. */
        val each: Map<Long, SourceChapters.Decision>,
        /** Addresses no chapter has any more. */
        val left: List<String>,
    )

    /**
     * [aside] are rows the file has no chapter for. They stay on this device, beside the list. [gone] are such rows
     * without any reading: they go.
     */
    fun move(chapters: List<ChapterRows>, aside: List<ChapterEntity> = emptyList(), gone: List<ChapterEntity> = emptyList()): Moved {
        val moving = chapters.flatMap { chapter -> chapter.rows.filter { it.url != chapter.url } } + (aside + gone).filter { !isAbsentChapter(it.url) }
        val ofRow = chapters.flatMap { chapter -> chapter.rows.map { it.id to chapter } }.toMap()
        val before = moving.associate { it.id to it.url }
        val alone = LibraryMirror.decisions(sql, novel.id, novel.sourceId, novel.url, before)
        LibraryMirror.withdraw(
            sql, novel.id, novel.sourceId, novel.url, before,
            ofRow.mapValues { (_, chapter) -> ChapterMark(chapter.url, chapter.title, chapter.number.toString().toDouble()) },
        )
        gone.forEach { sql.execute("DELETE FROM chapters WHERE id = ?", listOf(it.id)) }
        val decisions = HashMap(alone)
        val kept = chapters.filter { it.rows.isNotEmpty() }.associate { it.url to join(it.rows) }
        for (chapter in chapters) if (chapter.rows.size > 1) {
            chapter.rows.mapNotNull { alone[it.id] }.reduceOrNull { all, next -> all.with(next) }?.let { decisions[kept.getValue(chapter.url).id] = it }
        }

        val away = aside.filter { !isAbsentChapter(it.url) }.associate { it.url to absentChapterAddress() }
        val to = away + chapters.flatMap { chapter -> chapter.rows.map { it.url to chapter.url } }.filter { (old, new) -> old != new }
        // No address is another chapter's old one: a file names each of its documents once.
        for (row in aside + kept.values) to[row.url]?.let { readdress(row, it) }
        LibraryMirror.addressesFollow(sql, novel.id, novel.sourceId, novel.url, to)
        return Moved(kept, decisions, alone, moving.map { it.url })
    }

    /** One row for all that is known of a chapter. That it was read counts more than a place in it, and that anyone may know it more than not. */
    private fun join(rows: List<ChapterEntity>): ChapterEntity {
        if (rows.size == 1) return rows.single()
        val private = sql.query("SELECT chapterId FROM ${LibraryMirror.READ_REQUESTS} WHERE onlyHere > 0") { it.long(0)!! }.toHashSet()
        val row = rows.sortedWith(
            compareByDescending<ChapterEntity> { it.read }.thenBy { it.id in private }
                .thenByDescending { it.readProgress }.thenByDescending { it.id in oldPlaces }.thenByDescending { it.downloadStatus },
        ).first()
        val others = rows.filter { it.id != row.id }
        val places = rows.joinToString { "?" }
        // Entries of earlier versions know their chapter only by its address.
        val named = "novelId = ? AND (chapterId IN ($places) OR chapterId IS NULL AND chapterUrl IN ($places))"
        val all = listOf<Any?>(novel.id) + rows.map { it.id } + rows.map { it.url }
        // A chapter is in History once, as of its last opening. The older entries go first: one of them can have this row.
        val opened = sql.query("SELECT id FROM reading_history WHERE $named ORDER BY openedAt DESC, id DESC", all) { it.long(0)!! }
        for (entry in opened.drop(1)) sql.execute("DELETE FROM reading_history WHERE id = ?", listOf(entry))
        opened.firstOrNull()?.let { sql.execute("UPDATE reading_history SET chapterId = ? WHERE id = ?", listOf(row.id, it)) }
        sql.execute("UPDATE library_updates SET chapterId = ? WHERE $named", listOf<Any?>(row.id) + all)
        val first = rows.filter { it.id !in private }.mapNotNull { it.firstReadAt }.minOrNull()
        if (first != null && row.id !in private && first != row.firstReadAt) LibraryMirror.unnoticed(sql) {
            sql.execute("UPDATE chapters SET firstReadAt = ? WHERE id = ?", listOf(first, row.id))
        }
        for (other in others) sql.execute("DELETE FROM chapters WHERE id = ?", listOf(other.id))
        return row.copy(firstReadAt = first ?: row.firstReadAt)
    }

    private fun readdress(row: ChapterEntity, to: String) {
        // The trigger takes a place in the text for one of another chapter.
        val checkpoint = sql.query("SELECT state FROM reading_checkpoints WHERE chapterId = ?", listOf(row.id)) { it.text(0)!! }.firstOrNull()
        sql.execute("UPDATE chapters SET url = ? WHERE id = ?", listOf(to, row.id))
        checkpoint?.let { runCatching { decodeReadingCheckpoint(it) }.getOrNull() }?.let { state ->
            val observation = state.binding.observation
            val key = observation.key.copy(url = to)
            val moved = state.copy(
                binding = state.binding.copy(observation = observation.copy(key = key)), anchor = state.anchor?.copy(key = key),
            )
            sql.execute("INSERT OR REPLACE INTO reading_checkpoints (chapterId, state) VALUES (?, ?)", listOf(row.id, encodeReadingCheckpoint(moved)))
        }
        sql.execute(
            "UPDATE OR REPLACE reading_history SET chapterUrl = ?, novelId = ?, chapterId = ? WHERE novelUrl = ? AND chapterUrl = ? " +
                "AND (novelId = ? OR novelId IS NULL) AND (chapterId = ? OR chapterId IS NULL)",
            listOf(to, novel.id, row.id, novel.url, row.url, novel.id, row.id),
        )
        // An entry that came from another address of the same chapter.
        sql.execute("UPDATE reading_history SET chapterUrl = ? WHERE novelId = ? AND chapterId = ?", listOf(to, novel.id, row.id))
        sql.execute(
            "UPDATE library_updates SET chapterUrl = ?, chapterId = ? WHERE novelId = ? AND (chapterId = ? OR chapterId IS NULL AND chapterUrl = ?)",
            listOf(to, row.id, novel.id, row.id, row.url),
        )
    }
}

/** What an EPUB from a file does to the rows it has, after those at addresses of an earlier version moved. */
internal class BookRows(val changes: List<ChapterChange>, val left: List<String>)

/**
 * Earlier versions wrote some addresses in books with odd links in another way: with the query of a link, or in other
 * letters than the link has. Such a row is known by its document, when only one chapter is in that.
 */
internal fun rowsOfBook(sql: SyncSql, novel: NovelEntity, rows: List<ChapterEntity>, parsed: ParsedBook): BookRows {
    val urls = bookChapterUrls(novel.url, parsed, keyed = true)
    val known = urls.toHashSet()
    val spelled = urls.groupBy(::documentOf).filterValues { it.size == 1 }.mapValues { it.value.single() }
    val odd = rows.filter { it.url !in known }.mapNotNull { row -> spelled[documentOf(row.url)]?.let { it to row } }.groupBy({ it.first }, { it.second })
    if (!novel.url.startsWith("epub:") || odd.isEmpty()) return BookRows(keyedChanges(novel.url, rows, parsed), emptyList())

    val byUrl = rows.associateBy { it.url }
    val moved = ChapterMove(sql, novel).move(
        urls.mapIndexedNotNull { index, url ->
            val same = odd[url] ?: return@mapIndexedNotNull null
            ChapterRows(url, parsed.chapters[index].title, index + 1f, listOfNotNull(byUrl[url]) + same)
        },
    )
    // Sync has to know from when a mark is, that goes out for the new address.
    for (row in moved.rows.values) sql.put(
        SourceChapterEntity(row.id, "", "", joinTitles(listOf(row.name)), listed = true, moved.decisions[row.id]?.toString().orEmpty()),
    )
    val gone = odd.values.flatten().mapTo(HashSet()) { it.id }
    val changes = keyedChanges(novel.url, rows.filter { it.id !in gone && it.url !in moved.rows } + moved.rows.map { (url, row) -> row.copy(url = url) }, parsed)
    return BookRows(changes.map { it.copy(reused = moved.rows[it.url]?.let { row -> row.url != it.url } == true) }, moved.left)
}

/**
 * The document of an EPUB that the chapter address [url] names, without a place in it and however the link was written:
 * in other letters, with `%XX`, with a slash at the start or with backslashes.
 */
internal fun documentOf(url: String): String {
    val link = url.substringBefore('#').substringBefore('?')
    val file = if (hasLastingAddress(link)) link.indexOf('/') + 1 else 0
    // A `+` is no space here, and a `%` with nothing to read stays.
    val path = link.substring(file).let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
    return link.substring(0, file) + path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        .joinToString("/").lowercase(Locale.ROOT)
}

internal fun SyncSql.put(chapter: SourceChapterEntity) = execute(
    "INSERT OR REPLACE INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) VALUES (?, ?, ?, ?, ?, ?)",
    listOf(chapter.chapterId, chapter.text, chapter.pictures, chapter.titles, if (chapter.listed) 1L else 0L, chapter.others),
)
