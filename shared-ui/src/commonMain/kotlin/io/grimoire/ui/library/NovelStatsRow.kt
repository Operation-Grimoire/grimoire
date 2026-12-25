package io.grimoire.ui.library

import io.grimoire.ui.resources.*
import io.grimoire.ui.icon.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.ui.theme.premiumGold

/** An imported book that is not on this device, but in the account's Book Locker. */
enum class CloudBookState { CLOUD_ONLY, DOWNLOADING }

@Composable
private fun CloudBookState.label(): String = stringResource(
    when (this) {
        CloudBookState.CLOUD_ONLY -> Res.string.library_cloud_only
        CloudBookState.DOWNLOADING -> Res.string.library_cloud_downloading
    },
)

data class NovelBadgeVisibility(
    val showDownloaded: Boolean,
    val showLocked: Boolean,
) {
    val any: Boolean get() = showDownloaded || showLocked
}

fun resolveBadgeVisibility(
    stats: ChapterCounts?,
    showDownloadedBadge: Boolean,
    showLockedBadge: Boolean,
): NovelBadgeVisibility {
    if (stats == null) return NovelBadgeVisibility(false, false)
    return NovelBadgeVisibility(
        showDownloaded = showDownloadedBadge && stats.downloadedCount > 0,
        showLocked = showLockedBadge && stats.lockedCount > 0,
    )
}

@Composable
fun NovelStatsRowInline(
    stats: ChapterCounts?,
    visibility: NovelBadgeVisibility,
    modifier: Modifier = Modifier,
    userRating: Int? = null,
    cloud: CloudBookState? = null,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (cloud != null) {
            InlineBadge(
                icon = AppIcons.CloudDownload,
                contentDescription = null,
                text = cloud.label(),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (stats != null && visibility.showDownloaded) {
            InlineBadge(
                icon = AppIcons.Download,
                contentDescription = null,
                text = "${stats.downloadedCount}",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (stats != null && visibility.showLocked) {
            InlineBadge(
                icon = AppIcons.Lock,
                contentDescription = stringResource(Res.string.library_locked_chapters),
                text = "${stats.lockedCount}",
                tint = MaterialTheme.colorScheme.premiumGold,
            )
        }
        if (userRating != null) {
            InlineBadge(
                icon = AppIcons.Star,
                contentDescription = stringResource(Res.string.novel_your_rating),
                text = "$userRating/10",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun InlineBadge(
    icon: ImageVector,
    contentDescription: String?,
    text: String,
    tint: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(14.dp),
            tint = tint,
        )
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun NovelCountBadgeOverlay(
    count: Int,
    icon: ImageVector,
    iconContentDescription: String?,
    iconTint: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                MaterialTheme.shapes.extraSmall,
            )
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            icon,
            contentDescription = iconContentDescription,
            tint = iconTint,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

/**
 * Cover overlay showing the user's own 1–10 rating (star + score). Callers gate it on the
 * novel having a rating and on the "Show rating badge" preference.
 */
@Composable
fun NovelRatingBadgeOverlay(
    rating: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                MaterialTheme.shapes.extraSmall,
            )
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            AppIcons.Star,
            contentDescription = stringResource(Res.string.novel_your_rating),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = "$rating",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

/**
 * Cover overlay that flags an imported-EPUB (local) novel so it reads as distinct
 * from extension-backed novels at a glance. Rendered top-left; callers gate it on
 * the novel being local and on the user's "Show EPUB badge" preference.
 */
@Composable
fun NovelEpubBadgeOverlay(
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                MaterialTheme.shapes.extraSmall,
            )
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            AppIcons.MenuBook,
            contentDescription = stringResource(Res.string.library_epub_badge),
            tint = Color.White,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = stringResource(Res.string.library_epub_badge),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

/** Cover overlay of an imported book that has to be downloaded before it can be read. */
@Composable
fun NovelCloudBadgeOverlay(
    state: CloudBookState,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                MaterialTheme.shapes.extraSmall,
            )
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            AppIcons.CloudDownload,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = state.label(),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
