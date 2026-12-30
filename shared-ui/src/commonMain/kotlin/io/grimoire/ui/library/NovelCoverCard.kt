package io.grimoire.ui.library

import io.grimoire.ui.icon.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.ui.theme.premiumGold

import io.grimoire.ui.resources.*

private val CoverShape = RoundedCornerShape(8.dp)
private val SelectionBorder = 3.dp

/**
 * Library grid card: the cover with how far the novel is read and its other badges, and the title
 * below. [showUnreadBadge] is the count of chapters left, [showReadBadge] the progress line and
 * the check of a finished novel.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NovelCoverCard(
    title: String,
    /** The cover image; it gets the card's 2:3 size and shape as its modifier. */
    cover: @Composable (Modifier) -> Unit,
    stats: ChapterCounts?,
    includeLockedInTotals: Boolean,
    showUnreadBadge: Boolean,
    showReadBadge: Boolean,
    showDownloadedBadge: Boolean,
    showLockedBadge: Boolean,
    showRatingBadge: Boolean,
    showEpubBadge: Boolean,
    isEpub: Boolean,
    userRating: Int?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Set for a book that is not on this device; shown whatever badges are chosen. */
    cloud: CloudBookState? = null,
    selectionMode: Boolean = selected,
) {
    Box(modifier) {
        Column(
            Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .semantics { if (selectionMode) this.selected = selected }
        ) {
            Box {
                cover(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f / 3f)
                        .clip(CoverShape)
                        .then(
                            if (selected) Modifier.border(
                                width = SelectionBorder,
                                color = MaterialTheme.colorScheme.primary,
                                shape = CoverShape,
                            ) else Modifier
                        ),
                )
                val visibility = resolveBadgeVisibility(
                    stats = stats,
                    showDownloadedBadge = showDownloadedBadge,
                    showLockedBadge = showLockedBadge,
                )
                val marks = readingMarks(stats, includeLockedInTotals, showUnreadBadge, showReadBadge)
                CoverProgressLine(marks, CoverShape, if (selected) SelectionBorder else 0.dp)
                ReadingBadge(
                    marks,
                    Modifier
                        .align(Alignment.BottomEnd)
                        // Clear of the line wherever it can be, so that counts line up across
                        // covers and selecting one does not move its count.
                        .padding(end = 4.dp, bottom = if (showReadBadge) 10.dp else 4.dp),
                )
                Column(
                    modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(Modifier.fillMaxWidth()) {
                        if (showEpubBadge && isEpub) NovelEpubBadgeOverlay()
                        Spacer(Modifier.weight(1f))
                        // Download / locked counts and the user rating share the top-right
                        // column, away from the unread count in the bottom corner.
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (stats != null && visibility.showDownloaded) {
                                NovelCountBadgeOverlay(
                                    count = stats.downloadedCount,
                                    icon = AppIcons.Download,
                                    iconContentDescription = null,
                                    iconTint = Color.White,
                                )
                            }
                            if (stats != null && visibility.showLocked) {
                                NovelCountBadgeOverlay(
                                    count = stats.lockedCount,
                                    icon = AppIcons.Lock,
                                    iconContentDescription = stringResource(
                                        Res.string.library_locked_chapters,
                                    ),
                                    iconTint = MaterialTheme.colorScheme.premiumGold,
                                )
                            }
                            if (showRatingBadge && userRating != null) {
                                NovelRatingBadgeOverlay(rating = userRating)
                            }
                        }
                    }
                    // Below the others, where it has the whole width of the cover.
                    if (cloud != null) NovelCloudBadgeOverlay(cloud)
                }
            }
            Text(
                title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}
