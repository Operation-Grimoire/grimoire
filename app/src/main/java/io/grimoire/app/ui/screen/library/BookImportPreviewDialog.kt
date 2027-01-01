package io.grimoire.app.ui.screen.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.size
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.grimoire.ui.component.rememberSynopsisAnnotatedString
import io.grimoire.app.R
import io.grimoire.app.data.book.StagedBook
import java.nio.ByteBuffer

/**
 * What is about to be added to the library. [staged] is null while the file is still being read.
 * With [canLeave] an import that waits for sync can be cancelled.
 */
@Composable
internal fun BookImportPreviewDialog(
    staged: StagedBook?,
    importing: Boolean,
    canLeave: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (canLeave) onDismiss() },
        title = { Text(stringResource(R.string.book_import_title)) },
        text = {
            if (staged != null) BookDetails(staged)
            else Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.book_import_reading))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = staged != null && !importing) {
                // The label keeps its room under the spinner, so the buttons stay where they are.
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.book_import_add), Modifier.alpha(if (importing) 0f else 1f))
                    if (importing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = canLeave) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun BookDetails(staged: StagedBook) {
    val author = staged.author?.takeIf { it.isNotBlank() }
    val description = staged.description?.takeIf { it.isNotBlank() }
    val coverBytes = staged.coverBytes
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (coverBytes != null) {
                AsyncImage(
                    model = ByteBuffer.wrap(coverBytes),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(96.dp)
                        .aspectRatio(2f / 3f)
                        .clip(MaterialTheme.shapes.small),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(staged.title, style = MaterialTheme.typography.titleMedium)
                if (author != null) {
                    Text(
                        author,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    pluralStringResource(
                        R.plurals.library_chapter_count,
                        staged.chapterCount,
                        staged.chapterCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (staged.genres.isNotEmpty()) {
                    Text(
                        staged.genres.joinToString(
                            separator = stringResource(R.string.library_genre_separator),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (description != null) {
            Text(
                // An EPUB's description is often HTML.
                rememberSynopsisAnnotatedString(description),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}
