package io.grimoire.app.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** What is selected on a page, by the ids of its log. */
@Stable
internal class LogSelection {
    private var picked by mutableStateOf(emptySet<Long>())

    val ids: Set<Long> get() = picked
    val active: Boolean get() = picked.isNotEmpty()

    fun containsAll(ids: Collection<Long>): Boolean = picked.containsAll(ids)

    /** Selects all of [ids], or none of them if all were. */
    fun toggle(ids: Collection<Long>) {
        picked = if (containsAll(ids)) picked - ids.toSet() else picked + ids
    }

    fun set(ids: Set<Long>) { picked = ids }
    fun clear() { picked = emptySet() }

    /** Entries can leave the page while they are selected, as when hidden categories are locked. */
    fun keepOnly(shown: Set<Long>) {
        if (!shown.containsAll(picked)) picked = picked intersect shown
    }
}

/**
 * The list of Updates, History and Downloads. A tap opens a chapter, or the row in place when it
 * has several. A long press selects, and then opens rows. [bottomSpace] keeps the last row clear
 * of what floats at the bottom.
 */
@Composable
internal fun <H, L : LogLine> NovelLogList(
    log: LogList<H, L>,
    groups: LogGroupState,
    selection: LogSelection,
    onOpen: (row: LogRow<L>) -> Unit,
    onOpenChapter: (L) -> Unit,
    modifier: Modifier = Modifier,
    bottomSpace: Dp = 0.dp,
    trailing: (@Composable (LogRow<L>) -> Unit)? = null,
    lineTrailing: (@Composable (L) -> Unit)? = null,
    heading: @Composable (H) -> Unit,
) {
    // Only copies references when something is open; the rows themselves are made elsewhere.
    val items = groups.run { remember(log, this, openRows) { log.items(this) } }
    ScrollToTopBox(modifier, bottomSpace = bottomSpace) { listState ->
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = bottomSpace), modifier = Modifier.fillMaxSize()) {
            // Holds the scroll position at the top, so that what is added there comes into view.
            item(key = "top") { Spacer(Modifier) }
            // A removed title can belong to a shelf that just locked. Its pixels
            // must leave with its row, before the public frame reaches Recents.
            items(items, key = { it.key }, contentType = { it::class }) { item ->
                when (item) {
                    is LogItem.Heading -> Box(Modifier.animateItem()) { heading(item.heading) }
                    is LogItem.Row -> {
                        val row = item.row
                        NovelLogRow(
                            row = row,
                            expanded = groups.isExpanded(row.key),
                            selected = if (selection.active) selection.containsAll(row.ids) else null,
                            onClick = {
                                when {
                                    selection.active -> selection.toggle(row.ids)
                                    row.opensInPlace -> groups.toggle(row.key)
                                    else -> onOpen(row)
                                }
                            },
                            onLongClick = {
                                if (selection.active && row.opensInPlace) groups.toggle(row.key) else selection.toggle(row.ids)
                            },
                            onToggleExpanded = { groups.toggle(row.key) },
                            modifier = Modifier.animateItem(fadeOutSpec = null),
                            trailing = trailing?.let { { it(row) } },
                        )
                    }
                    is LogItem.Line -> {
                        val line = item.line
                        LogChapterLine(
                            line = line,
                            selected = if (selection.active) selection.containsAll(line.ids) else null,
                            onClick = { if (selection.active) selection.toggle(line.ids) else onOpenChapter(line) },
                            onLongClick = { selection.toggle(line.ids) },
                            modifier = Modifier.animateItem(fadeOutSpec = null),
                            trailing = lineTrailing?.let { { it(line) } },
                        )
                    }
                    is LogItem.ShowMore -> ShowMoreLine(onClick = { groups.showAll(item.row.key) }, Modifier.animateItem())
                }
            }
        }
    }
}
