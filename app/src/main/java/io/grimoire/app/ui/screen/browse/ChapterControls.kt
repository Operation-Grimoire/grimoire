package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.tour.TourKey
import io.grimoire.app.ui.tour.tourTarget
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.ReadProgressLine
import io.grimoire.ui.icon.*

/**
 * Above the chapter list: how far the reader is, what is downloaded, and Jump, Sort and Search.
 * [readFraction] is null while [summary] says something else, and the line keeps its place.
 */
@Composable
internal fun ChapterControls(
    summary: String,
    readFraction: Float?,
    downloads: DownloadSummary?,
    onDownloads: (() -> Unit)?,
    showTools: Boolean,
    toolsEnabled: Boolean,
    sort: ChapterSort,
    hasUploadDates: Boolean,
    onJump: () -> Unit,
    onSearch: () -> Unit,
    onSort: (ChapterSort) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(summary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (downloads != null) DownloadState(downloads, onDownloads)
        }
        if (readFraction != null) {
            // The text above it says the same, so the line itself stays silent.
            ReadProgressLine(readFraction, description = null, modifier = Modifier.padding(horizontal = 16.dp))
        } else {
            Spacer(Modifier.height(4.dp))
        }
        if (showTools) Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onJump, enabled = toolsEnabled) { Text(stringResource(R.string.novel_jump_action)) }
            SortButton(sort, hasUploadDates, toolsEnabled, onSort)
            Spacer(Modifier.weight(1f))
            val search = stringResource(R.string.novel_search_chapters)
            PlainTooltipIconButton(onClick = onSearch, tooltip = search, enabled = toolsEnabled) {
                Icon(AppIcons.Search, contentDescription = search)
            }
        }
    }
}

/** What is downloaded. With [onClick] it opens the download actions; without, it only says so. */
@Composable
private fun DownloadState(summary: DownloadSummary, onClick: (() -> Unit)?) {
    val text = when (summary) {
        DownloadSummary.Nothing -> if (onClick == null) return else stringResource(R.string.novel_download)
        DownloadSummary.All -> stringResource(R.string.novel_all_downloaded)
        is DownloadSummary.Some -> pluralStringResource(R.plurals.downloads_count_downloaded, summary.count, summary.count)
        is DownloadSummary.Downloading -> pluralStringResource(R.plurals.downloads_count_downloading, summary.count, summary.count)
    }
    if (onClick != null) {
        TextButton(onClick = onClick, modifier = Modifier.tourTarget(TourKey.NovelDownloads)) { Text(text) }
    } else {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
    }
}

@Composable
private fun SortButton(selected: ChapterSort, hasUploadDates: Boolean, enabled: Boolean, onSort: (ChapterSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.tourTarget(TourKey.NovelChapterTools),
        ) { Text(stringResource(R.string.library_sort_tab)) }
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
