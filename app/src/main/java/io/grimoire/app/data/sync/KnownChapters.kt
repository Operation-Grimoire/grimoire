package io.grimoire.app.data.sync

import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.reading.place.ContinueChapter
import io.grimoire.reading.place.ContinueRule
import io.grimoire.reading.sync.SyncRecords
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.decodeHlc

/** A chapter as the account records it: there is one only for a chapter read, marked or opened on some device. */
internal data class KnownChapter(
    val url: String,
    val title: String?,
    val number: Float?,
    val read: Boolean,
    val progress: Float,
    /** Where "Continue" would go. */
    val isPlace: Boolean = false,
)

/**
 * The records of the novel with [novelId], in reading order: by number, and without one by title,
 * where the numbers in a title count as numbers. One without a name or number says nothing and is
 * left out. A chapter of an EPUB can be recorded under its old number and under its lasting address,
 * or by several editions of the file: it is listed once, as it was recorded last.
 */
internal fun knownChapters(sql: SyncSql, novelId: String): List<KnownChapter> {
    val tables = sql.query(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name IN ('sync_chapter_states', 'sync_resumes')",
    ) { it.text(0)!! }
    if ("sync_chapter_states" !in tables) return emptyList()
    class Record(val id: String, val chapter: KnownChapter, val firstReadAt: Long?, val hlc: String) {
        /** The edition whose addresses this one belongs to. The old numbers, and the links of a website, are one too. */
        val edition = chapter.url.takeIf(::hasLastingAddress)?.substringBefore('/').orEmpty()
    }
    val all = sql.query(
        "SELECT id, chapterUrl, chapterTitle, chapterNumber, read, progress, firstReadAt, hlc " +
            "FROM sync_chapter_states WHERE novelId = ?",
        listOf(novelId),
    ) {
        Record(
            it.text(0)!!,
            KnownChapter(
                url = it.text(1)!!,
                title = it.text(2)?.takeIf { title -> title.isNotBlank() },
                number = it.double(3)?.toFloat()?.takeIf { number -> number >= 0f },
                read = it.long(4) != 0L,
                progress = it.double(5)?.toFloat() ?: 0f,
            ),
            it.long(6),
            it.text(7)!!,
        )
    }
    val editions = all.mapTo(HashSet()) { it.edition }
    // Two chapters of one edition can share a title. Those stay two.
    val records = if (editions.size < 2) all.toMutableList() else all.groupBy { it.chapter.title }.flatMapTo(ArrayList()) { (title, named) ->
        if (title == null) named else named.maxBy { decodeHlc(it.hlc) }.let { last -> named.filter { it.edition == last.edition } }
    }
    val resume = if ("sync_resumes" in tables) SyncRecords(sql).resume(novelId) else null
    // The chapter opened last may be listed by its other address, or have no record of its own yet.
    val last = resume?.let {
        records.firstOrNull { record -> record.id == resume.chapterId }
            ?: records.takeIf { editions.any(String::isNotEmpty) }?.singleOrNull { record -> record.chapter.title != null && record.chapter.title == resume.chapterTitle }
    }?.id ?: resume?.chapterId
    if (resume != null && records.none { it.id == last }) {
        val opened = KnownChapter(
            url = resume.chapterId,
            title = resume.chapterTitle?.takeIf { it.isNotBlank() },
            number = resume.chapterNumber?.toFloat()?.takeIf { it >= 0f },
            read = false,
            progress = 0f,
        )
        records.add(Record(resume.chapterId, opened, null, ""))
    }
    val ordered = records.filter { it.chapter.title != null || it.chapter.number != null }.sortedWith(
        compareBy<Record, Float?>(nullsFirst()) { it.chapter.number }
            .thenBy(TITLE_ORDER) { it.chapter.title.orEmpty() },
    )
    val place = ContinueRule.select(
        ordered.map {
            ContinueChapter(
                read = it.chapter.read,
                progress = it.chapter.progress.toDouble(),
                firstReadAt = it.firstReadAt,
            )
        },
        lastOpened = ordered.indexOfFirst { it.id == last },
        openedAt = resume?.hlc?.wallMillis,
    )
    return ordered.mapIndexed { index, record -> record.chapter.copy(isPlace = index == place) }
}

private val DIGITS_OR_NOT = Regex("\\d+|\\D+")

/** "Chapter 2" before "Chapter 10": runs of digits compare by their value, the rest as text. */
private val TITLE_ORDER = Comparator<String> { a, b ->
    val left = DIGITS_OR_NOT.findAll(a).map { it.value }.iterator()
    val right = DIGITS_OR_NOT.findAll(b).map { it.value }.iterator()
    while (left.hasNext() && right.hasNext()) {
        val x = left.next()
        val y = right.next()
        val order = if (x[0].isDigit() && y[0].isDigit()) {
            x.toBigInteger().compareTo(y.toBigInteger())
        } else {
            x.compareTo(y, ignoreCase = true)
        }
        if (order != 0) return@Comparator order
    }
    left.hasNext().compareTo(right.hasNext())
}
