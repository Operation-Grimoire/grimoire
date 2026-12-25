package io.grimoire.app.ui.component

import android.icu.text.NumberFormat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.ui.component.ReadProgressLine
import io.grimoire.ui.component.selectedRowColor
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ExpandLess
import io.grimoire.ui.icon.ExpandMore
import io.grimoire.ui.theme.premiumGold

private val RowInset = 16.dp
private val CoverWidth = 40.dp
private val CoverGap = 16.dp

/** Where the title of a row begins, and so its chapters when it is open. */
private val TextInset = RowInset + CoverWidth + CoverGap

/** Room for one icon button. */
private val TrailingSize = 48.dp

private const val FADED_COVER_ALPHA = 0.55f

/** Heading of a day or of a part of Downloads, with one action for all of it at the end. */
@Composable
internal fun LogHeading(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = RowInset, end = 4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

/**
 * The one row of Updates, History and Downloads: a novel with its chapters on the second line, if
 * it is about any.
 * [trailing] is an action or a download state, never a time or an arrow. [selected] is null while
 * nothing is being selected.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NovelLogRow(
    row: LogRow<*>,
    expanded: Boolean,
    selected: Boolean?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val faded = if (row.read) fadedRowColor() else null
    val secondary = faded ?: MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .background(if (selected == true) selectedRowColor() else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .semantics {
                if (selected != null) this.selected = selected
                // TalkBack says whether the row is open, and can open it while rows are selected.
                if (row.opensInPlace) {
                    if (expanded) collapse { onToggleExpanded(); true } else expand { onToggleExpanded(); true }
                }
            }
            .padding(start = RowInset, end = if (trailing == null) RowInset else 4.dp, top = 6.dp, bottom = 6.dp),
    ) {
        NovelCoverThumbnail(
            row.coverUrl,
            if (faded == null) Modifier else Modifier.alpha(FADED_COVER_ALPHA),
            width = CoverWidth,
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f).padding(start = CoverGap),
        ) {
            val end = (
                row.progress?.let { stringResource(R.string.log_progress, it.done, it.total) }
                    ?: row.time?.let { rememberTime(it) }
                )?.let<String, @Composable () -> Unit> { { EndText(it, secondary) } }
            val title = @Composable {
                TextWithDot(
                    text = row.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = faded ?: MaterialTheme.colorScheme.onSurface,
                    unread = row.unread,
                )
            }
            val span = row.span
            if (span == null) {
                // Nothing to say about chapters, so there is no second line.
                StartAndEnd(keepStartWhole = false, end = end, start = title)
            } else {
                title()
                // A name can be of any length, so it is cut. A number has to stay whole.
                StartAndEnd(keepStartWhole = span !is ChapterSpan.Named, end = end) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = spanText(span),
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (row.opensInPlace) Icon(
                            if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                            contentDescription = null,
                            tint = secondary,
                            modifier = Modifier.padding(start = 2.dp).size(20.dp),
                        )
                        row.lines.firstNotNullOfOrNull { it.tag }?.let { Tag(it) }
                    }
                }
            }
            row.progress?.let { ReadProgressLine(it.fraction, description = null, Modifier.padding(top = 4.dp)) }
            row.single?.problem?.let { ProblemText(it) }
        }
        if (trailing != null) TrailingSlot(trailing)
    }
}

/** One chapter of an open row. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LogChapterLine(
    line: LogLine,
    selected: Boolean?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val faded = if (line.read) fadedRowColor() else null
    val secondary = faded ?: MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .background(if (selected == true) selectedRowColor() else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .semantics { if (selected != null) this.selected = selected }
            .heightIn(min = 48.dp)
            .padding(start = TextInset, end = if (trailing == null) RowInset else 4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            val end = line.status?.let { stringResource(it) } ?: line.time?.let { rememberTime(it) }
            StartAndEnd(keepStartWhole = false, end = end?.let { { EndText(it, secondary) } }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextWithDot(
                        text = line.name.ifBlank { spanText(chapterSpan(listOf(line))) },
                        style = MaterialTheme.typography.bodyMedium,
                        color = faded ?: MaterialTheme.colorScheme.onSurface,
                        unread = line.unread,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    line.tag?.let { Tag(it) }
                }
            }
            line.problem?.let { ProblemText(it) }
        }
        if (trailing != null) TrailingSlot(trailing)
    }
}

/** Last line of an open row that has more chapters than it shows. */
@Composable
internal fun ShowMoreLine(onClick: () -> Unit, modifier: Modifier = Modifier, start: Dp = TextInset) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(start = start, end = RowInset),
    ) {
        Text(
            text = stringResource(R.string.action_show_more),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/** What a row calls its chapters, e.g. "Chapters 39 to 42". */
@Composable
internal fun spanText(span: ChapterSpan): String = when (span) {
    is ChapterSpan.Named -> span.name
    is ChapterSpan.One -> stringResource(R.string.novel_chapter_number, numberText(span.number))
    is ChapterSpan.Range -> stringResource(
        if (span.two) R.string.log_two_chapters else R.string.log_chapter_range,
        numberText(span.first), numberText(span.last),
    )
    is ChapterSpan.Count -> pluralStringResource(R.plurals.history_chapter_count, span.chapters, span.chapters)
}

/** "42" or "42.5", in the digits of the language. */
@Composable
private fun numberText(number: Float): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(number, locale) {
        NumberFormat.getInstance(locale).apply { isGroupingUsed = false; maximumFractionDigits = 2 }.format(number.toDouble())
    }
}

@Composable
private fun rememberTime(time: Long): String = remember(time, LocalConfiguration.current) { timeLabel(time) }

/** The dot always has its place; the text gives way. */
@Composable
private fun TextWithDot(text: String, style: TextStyle, color: Color, unread: Boolean, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Text(
            text = text,
            style = style,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (unread) {
            val description = stringResource(R.string.log_unread)
            Box(
                Modifier
                    .padding(start = 8.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .semantics { contentDescription = description },
            )
        }
    }
}

@Composable
private fun EndText(text: String, color: Color) {
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 1)
}

@Composable
private fun ProblemText(problem: Int) {
    Text(
        text = stringResource(problem),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

/** Marks chapters the source has just unlocked. */
@Composable
private fun Tag(text: Int) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.premiumGold,
        maxLines = 1,
        modifier = Modifier
            .padding(start = 8.dp)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(MaterialTheme.colorScheme.premiumGold.copy(alpha = 0.15f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun TrailingSlot(content: @Composable () -> Unit) {
    Box(Modifier.padding(start = 4.dp).size(TrailingSize), contentAlignment = Alignment.Center) { content() }
}

/**
 * [start] and, at the other end of the line, [end], which is never cut. Where they do not fit
 * together [start] is cut, but [end] goes on a line of its own if [keepStartWhole] or if less than
 * half of the line would be left, as with large text.
 */
@Composable
private fun StartAndEnd(
    keepStartWhole: Boolean,
    end: (@Composable () -> Unit)?,
    start: @Composable () -> Unit,
) {
    Layout(contents = listOf(start, end ?: {}), modifier = Modifier.fillMaxWidth()) { (starts, ends), constraints ->
        val width = constraints.maxWidth
        val last = ends.firstOrNull()?.measure(Constraints(maxWidth = width))
        val room = if (last == null) width else (width - last.width - 12.dp.roundToPx()).coerceAtLeast(0)
        val measurable = starts.firstOrNull()
        val stacked = last != null && measurable != null && (keepStartWhole || room < width / 2) &&
            measurable.maxIntrinsicWidth(Constraints.Infinity) > room
        val first = measurable?.measure(Constraints(maxWidth = if (stacked) width else room))
        val firstHeight = first?.height ?: 0
        val lastHeight = last?.height ?: 0
        val height = if (stacked) firstHeight + lastHeight else maxOf(firstHeight, lastHeight)
        layout(width, height) {
            first?.placeRelative(0, if (stacked) 0 else (height - firstHeight) / 2)
            last?.placeRelative(width - last.width, if (stacked) firstHeight else (height - lastHeight) / 2)
        }
    }
}
