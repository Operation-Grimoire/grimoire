package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

/** The line above the chapter list: how far the reader is, and Jump, Search and Sort. */
@Composable
internal fun ChapterControls(
    summary: String,
    showTools: Boolean,
    sort: ChapterSort,
    hasUploadDates: Boolean,
    onJump: () -> Unit,
    onSearch: () -> Unit,
    onSort: (ChapterSort) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(summary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
        if (showTools) {
            TextButton(onClick = onJump) { Text(stringResource(R.string.novel_jump_action)) }
            val search = stringResource(R.string.novel_search_chapters)
            PlainTooltipIconButton(onClick = onSearch, tooltip = search) {
                Icon(AppIcons.Search, contentDescription = search)
            }
            SortButton(sort, hasUploadDates, onSort)
        }
    }
}

@Composable
private fun SortButton(selected: ChapterSort, hasUploadDates: Boolean, onSort: (ChapterSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = stringResource(R.string.novel_sort_options)
        PlainTooltipIconButton(
            onClick = { expanded = true },
            tooltip = label,
            modifier = Modifier.tourTarget(TourKey.NovelChapterTools),
        ) {
            Icon(AppIcons.SwapVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ChapterSort.entries.forEach { sort ->
                val byDate = sort == ChapterSort.DATE_ASC || sort == ChapterSort.DATE_DESC
                if (byDate && !hasUploadDates) return@forEach
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (sort) {
                                    ChapterSort.NUMBER_ASC -> R.string.novel_sort_number_asc
                                    ChapterSort.NUMBER_DESC -> R.string.novel_sort_number_desc
                                    ChapterSort.DATE_ASC -> R.string.novel_sort_date_oldest
                                    ChapterSort.DATE_DESC -> R.string.novel_sort_date_newest
                                },
                            ),
                        )
                    },
                    onClick = {
                        onSort(sort)
                        expanded = false
                    },
                    trailingIcon = if (selected == sort) {
                        { Icon(AppIcons.Check, contentDescription = null) }
                    } else null,
                )
            }
        }
    }
}
