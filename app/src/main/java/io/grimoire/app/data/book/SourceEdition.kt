package io.grimoire.app.data.book

import io.grimoire.app.data.local.dao.CHAPTERS_WITH_READING_QUERY
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SourceChapters
import io.grimoire.reading.sync.ChapterMark
import io.grimoire.reading.sync.SyncSql

/** A source EPUB this device takes, after its rows took the addresses of the file and before the text is stored. */
internal class SourceEdition private constructor(
    private val novel: NovelEntity, private val parsed: ParsedBook, private val known: Map<Long, SourceChapterEntity>,
    /** What the file does to the rows. They have their addresses already. */
    val changes: List<ChapterChange>,
    /** By address, the stamps of what sync holds of a chapter that is not there any more. */
    private val others: Map<String, Set<String>>,
    /** By row, when the reader last did something to a chapter that is at another address now. */
    private val decisions: Map<Long, SourceChapters.Decision>,
    /** Addresses the file does not have. */
    val left: List<String>,
) {
    /** Notes what each chapter is known by from now on. After the text is stored: that read the pictures. */
    fun note(sql: SyncSql) {
        val ids = sql.query("SELECT url, id FROM chapters WHERE novelId = ?", listOf(novel.id)) { it.text(0)!! to it.long(1)!! }.toMap()
        val order = parsed.readingOrder()
        changes.forEachIndexed { index, change ->
            val old = change.row?.let { known[it.id] }?.takeUnless { change.reused }
            sql.put(
                sourceChapterIdentity(
                    ids.getValue(change.url), change.chapter,
                    // Where it did not move, another device may still know it by an earlier title.
                    order[index].titlesIn(parsed) + splitTitles(old?.titles.orEmpty()),
                    others = (others[change.url]?.toList() ?: splitTitles(old?.others.orEmpty()).filter { it != SourceChapters.SENT_AGAIN })
                        .plus(listOfNotNull(change.row?.let { decisions[it.id] }?.toString())).joinToString("\n"),
                ),
            )
        }
    }

    companion object {
        /**
         * Another file can hold a chapter at another position. Its row takes the address of that position, here and
         * once, and what names a chapter by its address follows. Sync sends what moved by the notes of its triggers.
         * A row the file does not have, or that is in doubt, keeps what was read of it beside the list.
         */
        fun take(sql: SyncSql, novel: NovelEntity, rows: List<ChapterEntity>, known: Map<Long, SourceChapterEntity>, parsed: ParsedBook): SourceEdition {
            val found = matchEdition(novel.url, rows, known, parsed)
            val holders = rows.associateBy { it.url }
            val changes = found.map { it.copy(row = it.row?.copy(url = it.url), reused = it.row?.id != holders[it.url]?.id) }
            val urls = changes.mapTo(HashSet()) { it.url }
            val vacated = changes.filter { it.reused && it.url in holders }.map { it.url }
            val others = LibraryMirror.chapterStamps(sql, novel.id, novel.sourceId, novel.url, vacated.associateWith { holders.getValue(it).id })

            val target = found.filter { it.row != null }.associate { it.row!!.id to it.url }
            val moving = rows.filter { target[it.id] != it.url }.associateBy { it.id }.mapValues { it.value.url }
            val decisions = LibraryMirror.decisions(sql, novel.id, novel.sourceId, novel.url, moving)
            LibraryMirror.withdraw(
                sql, novel.id, novel.sourceId, novel.url, moving,
                found.filter { it.row != null }.associate { it.row!!.id to ChapterMark(it.url, it.chapter.title, it.number.toString().toDouble()) },
            )
            val reading = sql.query(CHAPTERS_WITH_READING_QUERY.replace(":novelId", "?"), listOf(novel.id)) { it.long(0)!! }.toHashSet()
            val (aside, untouched) = rows.filter { it.id !in target }.partition { it.id in reading }
            untouched.forEach { sql.execute("DELETE FROM chapters WHERE id = ?", listOf(it.id)) }

            // By way of an address nobody has, because one chapter takes the address of the next.
            val leaving = (rows.filter { it.id in target && target[it.id] != it.url } + aside.filter { !isAbsentChapter(it.url) })
                .associateWith { absentChapterAddress() }
            sql.move(novel, leaving.map { (row, away) -> Move(row.id, row.url, away) })
            sql.move(novel, leaving.mapNotNull { (row, away) -> target[row.id]?.let { Move(row.id, away, it) } })
            // The record at an address may have been about another chapter. With the title it gets now it may fit, and
            // otherwise what was read here is said again.
            LibraryMirror.weighAgain(sql, novel.id, novel.sourceId, novel.url, target)
            for (row in aside) {
                sql.execute("DELETE FROM chapter_content WHERE chapterId = ?", listOf(row.id))
                sql.execute("UPDATE chapters SET downloadStatus = 0 WHERE id = ? AND downloadStatus != 0", listOf(row.id))
                val decision = decisions[row.id]?.toString().orEmpty()
                sql.put(
                    known[row.id]?.copy(listed = false, others = decision)
                        ?: SourceChapterEntity(row.id, "", "", joinTitles(listOf(row.name)), listed = false, others = decision),
                )
            }
            return SourceEdition(novel, parsed, known, changes, others, decisions, holders.keys.filter { it !in urls && !isAbsentChapter(it) })
        }

        private class Move(val row: Long, val from: String, val to: String)

        private fun SyncSql.move(novel: NovelEntity, moves: List<Move>) {
            for (move in moves) {
                execute("UPDATE chapters SET url = ? WHERE id = ?", listOf(move.to, move.row))
                execute(
                    "UPDATE OR REPLACE reading_history SET chapterUrl=?, novelId=?, chapterId=? " +
                        "WHERE novelUrl=? AND chapterUrl=? AND (novelId=? OR novelId IS NULL) " +
                        "AND (chapterId=? OR chapterId IS NULL)",
                    listOf(move.to, novel.id, move.row, novel.url, move.from, novel.id, move.row),
                )
                execute("UPDATE library_updates SET chapterUrl=?, chapterId=? WHERE novelId=? AND chapterUrl=? " +
                    "AND (chapterId=? OR chapterId IS NULL)", listOf(move.to, move.row, novel.id, move.from, move.row))
            }
            LibraryMirror.openingsFollow(this, novel.id, moves.associate { it.from to it.to })
        }

        private fun SyncSql.put(chapter: SourceChapterEntity) = execute(
            "INSERT OR REPLACE INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) VALUES (?, ?, ?, ?, ?, ?)",
            listOf(chapter.chapterId, chapter.text, chapter.pictures, chapter.titles, if (chapter.listed) 1L else 0L, chapter.others),
        )
    }
}
