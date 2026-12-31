package io.grimoire.ui.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.reading.place.effectivePlace
import io.grimoire.reading.place.shownPercent
import io.grimoire.ui.theme.premiumGold
import java.text.DateFormat
import java.util.Date

private const val READ_CONTENT_ALPHA = 0.38f

/**
 * Title color of a chapter in any list. Read chapters dim to signal "done"; locked chapters
 * use a gold accent instead, so the two states stay distinct.
 */
@Composable
fun chapterTitleColor(read: Boolean, locked: Boolean): Color = when {
    locked -> MaterialTheme.colorScheme.premiumGold
    read -> MaterialTheme.colorScheme.onSurface.copy(alpha = READ_CONTENT_ALPHA)
    else -> MaterialTheme.colorScheme.onSurface
}

/**
 * Chapter list row: title, upload date and read progress, and a platform [trailing] control
 * such as the lock or download state.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChapterRow(
    name: String,
    uploadDate: Long,
    read: Boolean,
    readProgress: Float,
    locked: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    containerColor: Color = Color.Unspecified,
    enabled: Boolean = true,
    trailing: @Composable () -> Unit = {},
    /** What else is to be said about the chapter. It joins its date and place in one second line. */
    note: String? = null,
) {
    val contentAlpha = if (read && !locked) READ_CONTENT_ALPHA else 1f
    val dateText = remember(uploadDate) {
        if (uploadDate > 0L) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(uploadDate)) else null
    }
    val place = effectivePlace(read, readProgress.toDouble())
    val progressText = if (!read && place > 0.0) "${shownPercent(read, readProgress.toDouble())}%" else null
    // Joined to a note, they read as one line about this chapter; apart, the note looked like its own thing.
    val details = listOfNotNull(dateText, progressText).let { details ->
        if (note == null) details else listOf((details + note).joinToString(" · "))
    }

    ListItem(
        colors = if (selected) {
            ListItemDefaults.colors(containerColor = selectedRowColor())
        } else {
            ListItemDefaults.colors(containerColor = containerColor)
        },
        headlineContent = {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = chapterTitleColor(read, locked),
                style = MaterialTheme.typography.bodyMedium)
        },
        supportingContent = if (details.isNotEmpty()) {
            {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    details.forEach { detail ->
                        Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        } else null,
        trailingContent = trailing,
        modifier = modifier.combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
    )
}
