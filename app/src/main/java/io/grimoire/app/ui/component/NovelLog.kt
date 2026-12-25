package io.grimoire.app.ui.component

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.floor

/** One chapter in a row of Updates, History or Downloads. */
internal interface LogLine {
    /** What selecting it selects: the page's own ids. More than one if a log has it twice. */
    val ids: List<Long>
    val name: String

    /** Below 0 when the source gives none. */
    val number: Float
    val time: Long? get() = null

    /** Both are false when it isn't known, or the page doesn't tell. */
    val unread: Boolean get() = false
    val read: Boolean get() = false

    /** A word for what is special about it. */
    @get:StringRes
    val tag: Int? get() = null

    /** Why something went wrong with it. */
    @get:StringRes
    val problem: Int? get() = null

    /** What it is doing, at the end of its line. */
    @get:StringRes
    val status: Int? get() = null
}

/** What a row calls its chapters. */
internal sealed interface ChapterSpan {
    data class Named(val name: String) : ChapterSpan
    data class One(val number: Float) : ChapterSpan

    /** Every chapter from [first] to [last], which are next to each other if [two]. */
    data class Range(val first: Float, val last: Float, val two: Boolean) : ChapterSpan
    data class Count(val chapters: Int) : ChapterSpan
}

/** Names a range only if no chapter is missing from it and none is there twice. */
internal fun chapterSpan(chapters: List<LogLine>): ChapterSpan {
    val single = chapters.singleOrNull()
    if (single != null) return when {
        single.number >= 0f -> ChapterSpan.One(single.number)
        single.name.isNotBlank() -> ChapterSpan.Named(single.name)
        else -> ChapterSpan.Count(1)
    }
    val numbers = chapters.map { it.number }.sorted()
    val inARow = numbers.isNotEmpty() && numbers.first() >= 0f && numbers.all { it == floor(it) } &&
        numbers.zipWithNext().all { (a, b) -> b == a + 1 }
    return if (inARow) ChapterSpan.Range(numbers.first(), numbers.last(), two = numbers.size == 2)
    else ChapterSpan.Count(chapters.size)
}

/** How many of [total] chapters are done. */
internal data class LogProgress(val done: Int, val total: Int) {
    val fraction: Float get() = if (total > 0) done.toFloat() / total else 0f
}

/**
 * One novel on one day, or in one part of Downloads. A row without [lines] is about the novel
 * itself, and one with a single line stands for that chapter.
 */
@Immutable
internal class LogRow<out L : LogLine>(
    /** Stays the same while the log grows, so that an open row stays open. */
    val key: String,
    val title: String,
    val coverUrl: String?,
    val ids: List<Long>,
    val lines: List<L>,
    val time: Long? = null,
    val progress: LogProgress? = null,
    val span: ChapterSpan? = if (lines.isEmpty()) null else chapterSpan(lines),
) {
    val single: L? get() = lines.singleOrNull()
    val opensInPlace: Boolean get() = lines.size > 1
    val unread: Boolean = lines.any { it.unread }
    val read: Boolean = lines.isNotEmpty() && lines.all { it.read }
}

internal class LogSection<out H, out L : LogLine>(val key: String, val heading: H, val rows: List<LogRow<L>>)

/** What one item of the list shows. */
internal sealed interface LogItem<out H, out L : LogLine> {
    val key: String

    class Heading<H>(override val key: String, val heading: H) : LogItem<H, Nothing>
    class Row<L : LogLine>(val row: LogRow<L>) : LogItem<Nothing, L> {
        override val key get() = row.key
    }
    class Line<L : LogLine>(val row: LogRow<L>, val line: L) : LogItem<Nothing, L> {
        override val key = "${row.key}/${line.ids.first()}"
    }
    class ShowMore<L : LogLine>(val row: LogRow<L>) : LogItem<Nothing, L> {
        override val key = "${row.key}/more"
    }
}

/**
 * A whole page, ready to show. Built away from the main thread: a log can have many thousands of
 * entries. It has no equals on purpose, because comparing two of them would be slow as well.
 */
@Immutable
internal class LogList<out H, out L : LogLine>(val sections: List<LogSection<H, L>>) {
    private val closed: List<LogItem<H, L>> = buildList {
        for (section in sections) {
            add(LogItem.Heading("heading-${section.key}", section.heading))
            for (row in section.rows) add(LogItem.Row(row))
        }
    }
    private val lines: Map<Long, @UnsafeVariance L> = buildMap {
        for (section in sections) for (row in section.rows) for (line in row.lines) for (id in line.ids) put(id, line)
    }
    val ids: Set<Long> = sections.flatMapTo(HashSet()) { section -> section.rows.flatMap { it.ids } }
    val isEmpty: Boolean get() = sections.isEmpty()

    /** The chapters that [ids] stand for, each once. */
    fun linesOf(ids: Set<Long>): List<L> = ids.mapNotNullTo(LinkedHashSet()) { lines[it] }.toList()

    /** The list with the rows that are open in [groups]. */
    fun items(groups: LogGroupState): List<LogItem<H, L>> {
        if (groups.noneOpen) return closed
        val items = ArrayList<LogItem<H, L>>(closed.size + 32)
        for (item in closed) {
            items += item
            val row = (item as? LogItem.Row)?.row ?: continue
            if (!row.opensInPlace || !groups.isExpanded(row.key)) continue
            val shown = groups.visibleRows(row.key, row.lines.size)
            for (index in 0 until shown) items += LogItem.Line(row, row.lines[index])
            if (shown < row.lines.size) items += LogItem.ShowMore(row)
        }
        return items
    }
}

/**
 * One row per novel per day, from entries that are newest first. The day begins at midnight in
 * [zone]. [row] gets a key and the entries of that novel on that day.
 */
internal fun <E, L : LogLine> daySections(
    entries: List<E>,
    zone: ZoneId,
    time: (E) -> Long,
    novel: (E) -> String,
    row: (key: String, entries: List<E>) -> LogRow<L>,
): List<LogSection<LocalDate, L>> = entries
    .groupBy { Instant.ofEpochMilli(time(it)).atZone(zone).toLocalDate() }
    .map { (day, onDay) ->
        LogSection(day.toString(), day, onDay.groupBy(novel).map { (key, group) -> row("$day/$key", group) })
    }

/** Chapters an open row shows before "Show more". */
internal const val LOG_GROUP_PREVIEW = 5

/** How many of a row's [size] chapters to show. Never hides a single one behind "Show more". */
internal fun visibleLogRows(size: Int, showAll: Boolean): Int =
    if (showAll || size <= LOG_GROUP_PREVIEW + 1) size else LOG_GROUP_PREVIEW

/** Which rows are open, and which of those show every chapter. Rows start closed. */
@Stable
internal class LogGroupState(expanded: Set<String> = emptySet(), full: Set<String> = emptySet()) {
    private var expandedKeys by mutableStateOf(expanded)
    private var fullKeys by mutableStateOf(full)

    val noneOpen: Boolean get() = expandedKeys.isEmpty()

    /** Changes whenever other lines are to be shown. */
    val openRows: Any get() = expandedKeys to fullKeys

    fun isExpanded(key: String): Boolean = key in expandedKeys

    fun toggle(key: String) {
        if (key in expandedKeys) {
            expandedKeys -= key
            fullKeys -= key
        } else {
            expandedKeys += key
        }
    }

    fun showAll(key: String) { fullKeys += key }

    fun visibleRows(key: String, size: Int): Int = visibleLogRows(size, key in fullKeys)

    companion object {
        val Saver = listSaver<LogGroupState, ArrayList<String>>(
            save = { listOf(ArrayList(it.expandedKeys), ArrayList(it.fullKeys)) },
            restore = { LogGroupState(it[0].toSet(), it[1].toSet()) },
        )
    }
}

@Composable
internal fun rememberLogGroupState(): LogGroupState =
    rememberSaveable(saver = LogGroupState.Saver) { LogGroupState() }
