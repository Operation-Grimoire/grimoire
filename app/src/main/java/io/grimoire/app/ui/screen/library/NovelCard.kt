package io.grimoire.app.ui.screen.library

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.grimoire.app.data.local.entity.NovelChapterStats
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.counts
import io.grimoire.app.ui.component.NovelCover
import io.grimoire.ui.library.CloudBookState
import io.grimoire.ui.library.NovelCoverCard

@Composable
internal fun NovelCard(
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
) = NovelCoverCard(
    title = novel.effectiveTitle,
    cover = { coverModifier -> NovelCover(novel.effectiveCoverModel(), coverModifier) },
    stats = stats?.counts(),
    includeLockedInTotals = badges.includeLockedInTotals,
    showUnreadBadge = badges.unread,
    showReadBadge = badges.read,
    showDownloadedBadge = badges.downloaded,
    showLockedBadge = badges.locked,
    showRatingBadge = badges.rating,
    showEpubBadge = badges.epub,
    isEpub = isEpub,
    cloud = cloud,
    userRating = novel.userRating,
    selected = selected,
    selectionMode = selectionMode,
    onClick = onClick,
    onLongClick = onLongClick,
    modifier = modifier,
)
