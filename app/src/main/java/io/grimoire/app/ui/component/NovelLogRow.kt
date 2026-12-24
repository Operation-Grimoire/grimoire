package io.grimoire.app.ui.component

import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.selectedRowColor
import io.grimoire.ui.icon.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.app.R

/** Rows an open group shows before "Show more". */
internal const val LOG_GROUP_PREVIEW = 5

/** Start inset that lines a group's child rows up with the title in the group header. */
internal val LogChildIndent = 56.dp

/** How many of a group's [size] rows to show. Never hides a single row behind "Show more". */
internal fun visibleLogRows(size: Int, showAll: Boolean): Int =
    if (showAll || size <= LOG_GROUP_PREVIEW + 1) size else LOG_GROUP_PREVIEW

/** Which groups of a log are open, and which of those show every row. Groups start closed. */
@Stable
internal class LogGroupState(expanded: Set<String> = emptySet(), full: Set<String> = emptySet()) {
    private var expandedKeys by mutableStateOf(expanded)
    private var fullKeys by mutableStateOf(full)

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

/** Day heading of a log: "Today", "Yesterday" or a date. */
@Composable
internal fun DayHeader(timestamp: Long) {
    Text(
        text = dayLabel(timestamp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
    )
}

/** One novel in Updates or History: cover, title and an optional second line. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NovelLogRow(
    coverUrl: String?,
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    titleColor: Color = Color.Unspecified,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    ListItem(
        colors = logRowColors(selected),
        leadingContent = { NovelCoverThumbnail(coverUrl) },
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = supporting,
        trailingContent = trailing,
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
    )
}

/**
 * Header of several log entries of one novel. [summary] says how many, [details] follow it on the
 * same line and [time] is at the end of the row.
 */
@Composable
internal fun NovelLogGroupHeader(
    coverUrl: String?,
    title: String,
    summary: String,
    expanded: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleExpanded: () -> Unit,
    time: String? = null,
    details: (@Composable () -> Unit)? = null,
) {
    NovelLogRow(
        coverUrl = coverUrl,
        title = title,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick,
        supporting = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogSupportingText(summary, Modifier.weight(1f, fill = false))
                details?.invoke()
            }
        },
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                time?.let { LogTime(it) }
                val label = stringResource(if (expanded) R.string.action_collapse else R.string.action_expand)
                PlainTooltipIconButton(onClick = onToggleExpanded, tooltip = label) {
                    Icon(
                        imageVector = if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                        contentDescription = label,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

/** Second line of a log row. */
@Composable
internal fun LogSupportingText(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
internal fun LogTime(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Last row of an open group that has more entries than it shows. */
@Composable
internal fun ShowMoreRow(onClick: () -> Unit, indent: Dp = LogChildIndent) {
    ListItem(
        headlineContent = {
            Text(
                text = stringResource(R.string.action_show_more),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        },
        modifier = Modifier
            .padding(start = indent)
            .clickable(onClick = onClick),
    )
}

internal class MenuAction(val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** The menu at the end of an app bar or a row, for actions that no icon explains. */
@Composable
internal fun ActionsMenu(vararg actions: MenuAction) {
    var open by remember { mutableStateOf(false) }
    Box {
        val label = stringResource(R.string.action_more_actions)
        PlainTooltipIconButton(onClick = { open = true }, tooltip = label) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (action in actions) {
                DropdownMenuItem(
                    text = { Text(action.label) },
                    enabled = action.enabled,
                    onClick = { open = false; action.onClick() },
                )
            }
        }
    }
}

@Composable
internal fun logRowColors(selected: Boolean) =
    if (selected) ListItemDefaults.colors(containerColor = selectedRowColor()) else ListItemDefaults.colors()
