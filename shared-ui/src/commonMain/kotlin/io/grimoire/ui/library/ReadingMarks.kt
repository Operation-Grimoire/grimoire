package io.grimoire.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.ui.component.ReadProgressLine
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Check
import io.grimoire.ui.resources.Res
import io.grimoire.ui.resources.library_all_read
import io.grimoire.ui.resources.library_unread_count
import io.grimoire.ui.resources.novel_read_progress
import org.jetbrains.compose.resources.stringResource

/** How far a novel is read, as its cover or row shows it. The grid and the list share this. */
data class ReadingMarks(
    /** Chapters left to read; 0 shows no count. */
    val unread: Int = 0,
    /** The progress line, or null when it is off or nothing is read yet. */
    val progress: ReadChapters? = null,
    /** Shows a check where the count would be. */
    val finished: Boolean = false,
) {
    /** True when there is a count or a check to show. */
    val hasBadge: Boolean get() = unread > 0 || finished
}

data class ReadChapters(val read: Int, val total: Int) {
    val fraction: Float get() = read.toFloat() / total
}

/**
 * [showUnread] controls the count, [showProgress] the line and the check. A novel without
 * chapters that count, or whose [counts] are still loading, shows nothing.
 */
fun readingMarks(
    counts: ChapterCounts?,
    includeLockedInTotals: Boolean,
    showUnread: Boolean,
    showProgress: Boolean,
): ReadingMarks {
    val total = counts?.effectiveTotal(includeLockedInTotals) ?: 0
    if (counts == null || total == 0) return ReadingMarks()
    val unread = counts.unreadCount(includeLockedInTotals)
    val read = total - unread
    return ReadingMarks(
        unread = if (showUnread) unread else 0,
        progress = if (showProgress && read > 0) ReadChapters(read, total) else null,
        finished = showProgress && unread == 0,
    )
}

/**
 * The progress line along the bottom edge of a cover, cut to the cover's [shape]. It brings its
 * own track, so it reads the same on every picture. On a selected cover it sits inside the
 * [selectionBorder], with a strip of track between the two so they do not run together.
 */
@Composable
fun BoxScope.CoverProgressLine(marks: ReadingMarks, shape: Shape, selectionBorder: Dp = 0.dp) {
    val progress = marks.progress ?: return
    val insideBorder = if (selectionBorder > 0.dp) {
        Modifier
            .background(
                MaterialTheme.colorScheme.surfaceContainerHighest,
                RoundedCornerShape(bottomStart = 5.dp, bottomEnd = 5.dp),
            )
            .padding(start = 2.dp, end = 2.dp, bottom = 2.dp)
    } else {
        Modifier
    }
    Box(
        Modifier.matchParentSize().clip(shape).padding(selectionBorder),
        contentAlignment = Alignment.BottomCenter,
    ) {
        ReadProgressLine(
            fraction = progress.fraction,
            // The check of a finished novel says it already.
            description = if (marks.finished) {
                null
            } else {
                stringResource(Res.string.novel_read_progress, progress.read, progress.total)
            },
            modifier = insideBorder,
        )
    }
}

/** The number of chapters left to read, or a check once the novel is finished. */
@Composable
fun ReadingBadge(marks: ReadingMarks, modifier: Modifier = Modifier) {
    if (!marks.hasBadge) return
    val style = MaterialTheme.typography.labelSmall
    Box(
        modifier
            .background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        if (marks.finished) {
            Icon(
                AppIcons.Check,
                contentDescription = stringResource(Res.string.library_all_read),
                tint = MaterialTheme.colorScheme.onPrimary,
                // As tall as a count, at any text size.
                modifier = Modifier.size(with(LocalDensity.current) { style.lineHeight.toDp() }),
            )
        } else {
            val description = stringResource(Res.string.library_unread_count, marks.unread)
            Text(
                text = "${marks.unread}",
                style = style,
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.semantics { contentDescription = description },
            )
        }
    }
}
