package io.grimoire.app.ui.screen.library

import io.grimoire.ui.component.selectedRowColor
import io.grimoire.ui.library.*
import io.grimoire.ui.icon.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.counts
import io.grimoire.app.ui.component.NovelCoverThumbnail

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NovelRow(
    novel: NovelEntity,
    stats: NovelChapterStats?,
    badges: LibraryBadges,
    isEpub: Boolean,
    cloud: CloudBookState?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    selectionMode: Boolean = selected,
) {
    val counts = stats?.counts()
    val visibility = resolveBadgeVisibility(
        stats = counts,
        showDownloadedBadge = badges.downloaded,
        showLockedBadge = badges.locked,
    )
    val marks = readingMarks(counts, badges.includeLockedInTotals, badges.unread, badges.read)
    val rating = novel.userRating.takeIf { badges.rating }
    val notify = novel.notifyOnNewChapters || novel.notifyOnNewLockedChapters
    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = if (selected) selectedRowColor() else Color.Transparent,
        ),
        headlineContent = { Text(novel.effectiveTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = when {
            cloud != null || visibility.any || rating != null -> {
                {
                    NovelStatsRowInline(
                        stats = counts,
                        visibility = visibility,
                        userRating = rating,
                        cloud = cloud,
                    )
                }
            }
            !novel.effectiveAuthor.isNullOrBlank() -> {
                { Text(novel.effectiveAuthor.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            else -> null
        },
        leadingContent = {
            Box {
                NovelCoverThumbnail(novel.effectiveCoverModel(), width = 48.dp)
                CoverProgressLine(marks, MaterialTheme.shapes.extraSmall)
                if (badges.epub && isEpub) {
                    NovelEpubBadgeOverlay(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(2.dp),
                    )
                }
            }
        },
        trailingContent = if (notify || novel.autoDownloadNewChapters || marks.hasBadge) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (notify) {
                        StatusIcon(AppIcons.Notifications, stringResource(R.string.novel_notifications_on))
                    }
                    if (novel.autoDownloadNewChapters) {
                        StatusIcon(AppIcons.CloudDownload, stringResource(R.string.novel_auto_download_on))
                    }
                    // Keeps its width without a badge, so the icons line up from row to row and stay
                    // put when the counts arrive.
                    Box(Modifier.widthIn(min = 36.dp), contentAlignment = Alignment.CenterEnd) {
                        ReadingBadge(marks)
                    }
                }
            }
        } else null,
        modifier = modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .semantics { if (selectionMode) this.selected = selected },
    )
}

@Composable
private fun StatusIcon(icon: ImageVector, description: String) {
    Icon(
        icon,
        contentDescription = description,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(18.dp),
    )
}
