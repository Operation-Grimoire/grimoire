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
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val counts = stats?.counts()
    val visibility = resolveBadgeVisibility(
        stats = counts,
        includeLockedInTotals = badges.includeLockedInTotals,
        showReadBadge = badges.read,
        showDownloadedBadge = badges.downloaded,
        showLockedBadge = badges.locked,
    )
    // The read fraction in the supporting line already says what is left.
    val unread = counts?.unreadCount(badges.includeLockedInTotals)
        ?.takeIf { badges.unread && !visibility.showRead } ?: 0
    val rating = novel.userRating.takeIf { badges.rating }
    val notify = novel.notifyOnNewChapters || novel.notifyOnNewLockedChapters
    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = if (selected) selectedRowColor() else Color.Transparent,
        ),
        headlineContent = { Text(novel.effectiveTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = when {
            visibility.any || rating != null -> {
                {
                    NovelStatsRowInline(
                        stats = counts,
                        includeLockedInTotals = badges.includeLockedInTotals,
                        visibility = visibility,
                        userRating = rating,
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
                if (badges.epub && isEpub) {
                    NovelEpubBadgeOverlay(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(2.dp),
                    )
                }
            }
        },
        trailingContent = if (notify || novel.autoDownloadNewChapters || unread > 0) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (notify) {
                        StatusIcon(AppIcons.Notifications, stringResource(R.string.library_notifications_enabled))
                    }
                    if (novel.autoDownloadNewChapters) {
                        StatusIcon(AppIcons.CloudDownload, stringResource(R.string.library_auto_download_enabled))
                    }
                    NovelUnreadBadge(unread)
                }
            }
        } else null,
        modifier = modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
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
