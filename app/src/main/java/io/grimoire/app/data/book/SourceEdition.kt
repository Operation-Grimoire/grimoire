package io.grimoire.app.data.book

import io.grimoire.app.data.local.dao.CHAPTERS_WITH_READING_QUERY
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.NumberWriters
import io.grimoire.app.data.sync.SourceChapters
import io.grimoire.app.data.sync.keepNumbers
import io.grimoire.app.data.sync.savedNumbers
import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.epub.newPagesRead
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.SyncLimits
import io.grimoire.reading.sync.SyncSql
import java.io.File

/** Where the chapters of a source EPUB are in its file: their [addresses] in their order, and what the old [numbers] mean. */
internal class SourceAddresses(val addresses: List<String>, val numbers: EpubNumbers) {
    companion object {
        /** Reads the lists of earlier versions from [file], the one with this [sha256] that [parsed] is of. */
        fun of(file: File, sha256: String, parsed: ParsedBook): SourceAddresses {
            val addresses = bookChapterUrls(LocalBooks.novelUrl("epub", sha256), parsed, keyed = true)
            return SourceAddresses(addresses, EpubNumbers.of(file, parsed.chapters.mapIndexedNotNull { at, chapter -> chapter.file?.let { it to addresses[at] } }.toMap()))
        }
    }
}

/** A source EPUB this device takes, after its rows took the addresses of the file and before the text is stored. */
internal class SourceEdition private constructor(
    private val novel: NovelEntity, private val titles: List<List<String>>, private val known: Map<Long, SourceChapterEntity>,
    /** What the file does to the rows. They have their addresses already. */
    val changes: List<ChapterChange>,
    private val moved: ChapterMove.Moved,
    /** Rows whose mark or place may have been meant for another chapter. */
    private val doubted: Set<Long>,
    /** Addresses of pages that count as read, because the reader was past them before the list had them. */
    private val passed: Set<String>,
) {
    /** Addresses the file does not have. */
    val left: List<String> get() = moved.left

    /** Notes what each chapter is known by from now on. After the text is stored: that read the pictures. */
    fun note(sql: SyncSql) {
        val ids = sql.query("SELECT url, id FROM chapters WHERE novelId = ?", listOf(novel.id)) { it.text(0)!! to it.long(1)!! }.toMap()
        changes.forEachIndexed { index, change ->
            // At another address the titles of another edition say nothing.
            val old = change.row?.let { known[it.id] }?.takeUnless { change.reused }
            val decided = change.row?.let { moved.decisions[it.id] ?: SourceChapters.decisionIn(splitTitles(old?.others.orEmpty())) }
            sql.put(
                sourceChapterIdentity(
                    ids.getValue(change.url), change.chapter, titles[index] + splitTitles(old?.titles.orEmpty()), others = decided?.toString().orEmpty(),
                ),
            )
        }
        // After the last write to these rows: one that names the mark is the reader's answer.
        for (row in doubted) sql.execute("INSERT OR REPLACE INTO numbered_marks (chapterId, app) VALUES (?, NULL)", listOf(row))
        readOnlyHere(sql, passed.map(ids::getValue))
        LibraryMirror.numbersToRead(sql, novel.id)
    }

    companion object {
        /**
         * Gives the [rows] of a source EPUB the addresses of the same chapters in its file, once, and what names a chapter
         * by its address follows. They have the numbers of an earlier version, or the addresses of another edition. A row
         * the file does not have keeps what was read of it beside the list.
         *
         * [same] says that the rows were made of this very file. Without that their titles and texts have to say so.
         */
        fun take(
            sql: SyncSql, novel: NovelEntity, rows: List<ChapterEntity>, known: Map<Long, SourceChapterEntity>,
            parsed: ParsedBook, file: SourceAddresses, same: Boolean,
        ): SourceEdition {
            val place = file.addresses.withIndex().associate { it.value to it.index }
            val titles = parsed.chapters.map { arrayListOf(it.title) }
            file.numbers.of(NumberingApp.PHONE).orEmpty().forEach { old -> old.address?.let(place::get)?.let { titles[it] += old.titles } }
            val marks = sql.query("SELECT chapterId, app FROM numbered_marks WHERE chapterId IN (SELECT id FROM chapters WHERE novelId = ?)", listOf(novel.id)) {
                it.long(0)!! to it.text(1)
            }.toMap()
            // Brought by a backup of this app, where only a backup did. The others are in doubt since the book got its addresses.
            val brought = marks.filterValues { it == PHONE }.keys
            val inDoubt = marks.keys - brought
            sql.execute("DELETE FROM numbered_marks WHERE chapterId IN (SELECT id FROM chapters WHERE novelId = ?)", listOf(novel.id))

            val numbered = Numbered(novel.url, rows.filter { it.url !in place }, known, brought, parsed, file, titles, same)
            val chapterOf = HashMap<Long, Int?>()
            for (row in rows) place[row.url]?.let { chapterOf[row.id] = it }
            chapterOf += numbered.chapters(place)
            fun byChapter() = rows.filter { chapterOf[it.id] != null }.groupBy { chapterOf.getValue(it.id)!! }
            matchEdition(novel.url, rows.filter { it.id !in chapterOf }, known, parsed.chapters, titles, byChapter().mapValues { it.value.first() })
                .forEach { (at, row) -> chapterOf[row.id] = at }

            val chapters = byChapter()
            val reading = sql.query(CHAPTERS_WITH_READING_QUERY.replace(":novelId", "?"), listOf(novel.id)) { it.long(0)!! }.toHashSet()
            val (aside, gone) = rows.filter { chapterOf[it.id] == null }.partition { it.id in reading }
            val mover = ChapterMove(sql, novel)
            val moved = mover.move(
                parsed.chapters.mapIndexed { at, chapter -> ChapterRows(file.addresses[at], chapter.title, at + 1f, chapters[at].orEmpty()) }, aside, gone,
            )
            for (row in aside) {
                sql.execute("DELETE FROM chapter_content WHERE chapterId = ?", listOf(row.id))
                sql.execute("UPDATE chapters SET downloadStatus = 0 WHERE id = ? AND downloadStatus != 0", listOf(row.id))
                val decision = (moved.decisions[row.id] ?: SourceChapters.decisionIn(splitTitles(known[row.id]?.others.orEmpty())))?.toString().orEmpty()
                sql.put(
                    known[row.id]?.copy(listed = false, others = decision)
                        ?: SourceChapterEntity(row.id, "", "", joinTitles(listOf(row.name)), listed = false, others = decision),
                )
            }

            val before = savedNumbers(sql, novel.id)
            if (before == null || rows.none { it.url in place }) {
                // An address of the edition before is where its row is now.
                val now = moved.rows.entries.associate { (url, row) -> row.url to url }
                keepNumbers(sql, novel.id, before?.followedBy(file.numbers, now::get) ?: file.numbers)
            }

            val writers = NumberWriters(sql)
            val doubted = chapters.entries.mapNotNullTo(HashSet()) { (at, rows) ->
                // The row that says what the one left says.
                val row = rows.maxWith(compareBy<ChapterEntity> { it.read }.thenBy { it.readProgress }.thenBy { it.id in mover.oldPlaces })
                moved.rows.getValue(file.addresses[at]).id.takeIf { row.id in inDoubt || row.id in reading && numbered.isDoubted(row, moved.each[row.id], writers) }
            }
            // Also beside the list: another edition can bring the chapter back.
            aside.mapNotNullTo(doubted) { row -> row.id.takeIf(inDoubt::contains) }
            return SourceEdition(
                novel, titles, known,
                parsed.chapters.mapIndexed { at, chapter ->
                    val row = moved.rows[file.addresses[at]]
                    ChapterChange(row?.copy(url = file.addresses[at]), file.addresses[at], at + 1f, chapter, reused = row != null && row.url != file.addresses[at])
                },
                moved, doubted, numbered.passed(chapters),
            )
        }
    }

    /** Those of [rows] that have an old number, and what it means in the [file]. */
    private class Numbered(
        novelUrl: String, rows: List<ChapterEntity>, private val known: Map<Long, SourceChapterEntity>, private val brought: Set<Long>,
        private val parsed: ParsedBook, private val file: SourceAddresses, private val names: List<List<String>>, same: Boolean,
    ) {
        private val places = file.addresses.withIndex().associate { it.value to it.index }
        private val numbers = rows.mapNotNull { row -> sourceChapterPlace(novelUrl, row.url)?.let { row to it } }.toMap()
        private val phone = file.numbers.of(NumberingApp.PHONE)
        private val computer = file.numbers.of(NumberingApp.COMPUTER)
        private val ofComputer = rows.mapNotNull { row -> computerChapterPlace(row.url)?.let { row to it } }.toMap()

        /** The rows are the list this app made of the file. */
        private val own: Boolean = phone != null && numbers.isNotEmpty() && numbers.size == phone.size &&
            numbers.values.toSet() == phone.indices.toSet() && numbers.all { (row, n) ->
                val named = isTitleOf(phone[n].titles + phone[n].chapterTitles(), row.name) ||
                    splitTitles(known[row.id]?.titles.orEmpty()).any { isTitleOf(phone[n].titles, it) }
                named || isText(row, phone[n]) ?: same
            }

        private fun EpubNumbers.Number.chapterTitles() = address?.let(places::get)?.let(names::get).orEmpty()

        /** Whether [row] has the text of the chapter at this number, or null when nothing says so. */
        private fun isText(row: ChapterEntity, number: EpubNumbers.Number): Boolean? {
            val text = known[row.id]?.text?.takeIf { it.isNotEmpty() } ?: return null
            val chapter = number.address?.let(places::get)?.let(parsed.chapters::get) ?: return null
            return text in chapter.textKeys(names[places.getValue(number.address!!)])
        }

        /** By row, the place of its chapter, or null for one that is no chapter now. Rows it says nothing of are not in it. */
        fun chapters(place: Map<String, Int>): Map<Long, Int?> {
            val found = HashMap<Long, Int?>()
            for ((row, n) in numbers) {
                val at = when {
                    own -> phone!![n].address
                    known[row.id]?.text.isNullOrEmpty() && known[row.id]?.pictures.isNullOrEmpty() ->
                        (if (phone?.getOrNull(n)?.let { isTitleOf(it.titles, row.name) } == true) phone[n].address
                        else file.numbers.chapterAt(n, row.name)) ?: continue
                    else -> continue
                }
                found[row.id] = at?.let(place::get)
            }
            for ((row, n) in ofComputer) found[row.id] = place[file.numbers.chapterAt(n, row.name, NumberingApp.COMPUTER) ?: continue]
            return found
        }

        /** Whether what [row] says came from an app that may have meant another chapter by its number. */
        fun isDoubted(row: ChapterEntity, decision: SourceChapters.Decision?, writers: NumberWriters): Boolean {
            val n = numbers[row] ?: return false
            val writer = Hlc.newest(decision?.mark, decision?.place)?.let { writers.of(it.deviceId) ?: return file.numbers.isDoubtful(NumberingApp.PHONE, n) }
                // A row that never had a text, and nothing says which app the backup was from.
                ?: NumberingApp.PHONE.takeIf { row.id in brought || row.id in known }
            return writer != NumberingApp.PHONE && file.numbers.isDoubtful(NumberingApp.PHONE, n)
        }

        /** See [newPagesRead]. Only where the list that was read by is known. */
        fun passed(chapters: Map<Int, List<ChapterEntity>>): Set<String> {
            val before = (when {
                own -> phone
                numbers.isEmpty() -> computer.takeIf { ofComputer.isNotEmpty() }
                else -> phone.takeIf { numbers.keys.all { it.id !in known } }
            })?.mapNotNullTo(HashSet()) { it.address } ?: return emptySet()
            return file.addresses.indices.toList().newPagesRead { at ->
                if (file.addresses[at] !in before) null else chapters[at].orEmpty().any { it.read }
            }.filter { at -> chapters[at].isNullOrEmpty() }.mapTo(HashSet()) { file.addresses[it] }
        }
    }
}

/** What `numbered_marks` calls this app, where a backup says that its numbers are ours. */
internal const val PHONE = "phone"

/**
 * Runs [write], which puts back whole rows of the novel. The trigger takes each of them for the reader's answer. Where
 * neither mark nor place is another one after it, nobody answered: `numbered_marks` has the row again as before. Unless
 * [write] adds the address of the chapter to the set it is given: then what it wrote is certain.
 */
internal inline fun <T> keepingDoubt(sql: SyncSql, novelId: Long, write: (certain: MutableSet<String>) -> T): T {
    val before = sql.query(
        "SELECT c.url, m.app, m.chapterId, c.read, c.readProgress FROM numbered_marks m JOIN chapters c ON c.id = m.chapterId WHERE c.novelId = ?", listOf(novelId),
    ) { it.text(0)!! to listOf(it.text(1), it.long(2), it.long(3), it.double(4)) }
    val certain = HashSet<String>()
    val written = write(certain)
    for ((url, row) in before) if (url !in certain) sql.execute(
        "INSERT OR IGNORE INTO numbered_marks (chapterId, app) SELECT id, ? FROM chapters WHERE id = ? AND read = ? AND readProgress = ?", row,
    )
    return written
}

/** When a page in `read_requests` was read, that no reader opened: the reader was past it before the list had it. */
internal const val PASSED = -1L

/** Those of the novel: see [readOnlyHere]. */
internal fun passedPages(sql: SyncSql, novelId: Long): Set<Long> = sql.query(
    "SELECT r.chapterId FROM ${LibraryMirror.READ_REQUESTS} r JOIN chapters c ON c.id = r.chapterId WHERE c.novelId = ? AND r.onlyHere > 0 AND r.at = $PASSED",
    listOf(novelId),
) { it.long(0)!! }.toHashSet()

/** Marks the chapters in [rows] read for this device alone: no reader did it, so nothing of it is sent or in a backup. */
internal fun readOnlyHere(sql: SyncSql, rows: Collection<Long>) {
    if (rows.isEmpty()) return
    // Without its triggers a mark made by hand would not end this one.
    LibraryMirror.watchPrivately(sql)
    LibraryMirror.unnoticed(sql) {
        for (row in rows) sql.execute("UPDATE chapters SET read = 1 WHERE id = ? AND read = 0", listOf(row))
    }
    for (row in rows) sql.execute(
        "INSERT OR REPLACE INTO ${LibraryMirror.READ_REQUESTS} (chapterId, read, at, onlyHere) SELECT id, 1, $PASSED, 1 FROM chapters WHERE id = ?", listOf(row),
    )
}
