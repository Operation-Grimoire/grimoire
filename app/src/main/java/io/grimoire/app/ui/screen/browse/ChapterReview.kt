package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.grimoire.app.R
import io.grimoire.app.data.local.ReviewChapter
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.reading.Reason

@Composable
internal fun ReviewButton(count: Int, open: () -> Unit) {
    OutlinedButton(open, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(stringResource(R.string.review_saved, count))
    }
}

/** Never put the selection or text in the saved state of an activity. */
@Composable
internal fun ChapterReview(
    copies: List<ReviewChapter>,
    load: suspend (Long) -> List<String>,
    delete: (Long?) -> Unit,
    close: () -> Unit,
) {
    var selection by remember { mutableStateOf<Long?>(null) }
    var deleting by remember(copies) { mutableStateOf<Long?>(null) }
    val open = copies.firstOrNull { it.id == selection && it.hasText }
    fun back() {
        if (open == null) close() else selection = null
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding()) {
                Text(open?.copy?.name ?: stringResource(R.string.review_saved, copies.size),
                    Modifier.padding(20.dp), style = MaterialTheme.typography.titleLarge)
                HorizontalDivider()
                if (open == null) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(copies, key = { it.id }) { row ->
                            CopyRow(row, { selection = row.id }, { deleting = row.id })
                            HorizontalDivider()
                        }
                    }
                } else {
                    val paragraphs by produceState<List<String>?>(null, open.id) { value = load(open.id) }
                    LazyColumn(Modifier.weight(1f).padding(horizontal = 20.dp)) {
                        val text = paragraphs
                        when {
                            text == null -> item { CircularProgressIndicator(Modifier.padding(20.dp)) }
                            text.isEmpty() -> item { Text(stringResource(R.string.reader_error_load), Modifier.padding(vertical = 12.dp)) }
                            else -> items(text) { Text(it, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge) }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = ::back) { Text(stringResource(R.string.action_close)) }
                    if (open == null) TextButton(onClick = { deleting = ALL }) {
                        Text(stringResource(R.string.review_delete_all), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        deleting?.let { target ->
            AlertDialog(
                onDismissRequest = { deleting = null },
                title = {
                    Text(if (target == ALL) stringResource(R.string.review_delete_question)
                    else stringResource(R.string.review_delete_one, copies.first { it.id == target }.copy.name))
                },
                confirmButton = {
                    TextButton(onClick = {
                        deleting = null
                        delete(target.takeUnless { it == ALL })
                    }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        }
    }
}

private const val ALL = -1L

@Composable
private fun CopyRow(row: ReviewChapter, open: () -> Unit, delete: () -> Unit) {
    val data = row.copy
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val details = listOfNotNull(
            data.number.takeIf { it >= 0f && it.isFinite() }?.let {
                stringResource(R.string.novel_chapter_number, LibraryMirror.formatChapterNumber(it.toDouble()))
            },
            if (row.hasText) stringResource(R.string.review_text) else null,
            if (data.mark) stringResource(if (data.read) R.string.review_mark else R.string.library_filter_unread_only) else null,
            if (data.place) stringResource(R.string.review_place) else null,
        )
        Text(details.joinToString(" · "), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(data.name, style = MaterialTheme.typography.titleMedium)
        val reason = when (row.reason) {
            Reason.RESTRICTED, Reason.DUPLICATE, Reason.SHARED, Reason.PLACEHOLDER, Reason.REPEATED -> R.string.review_shared
            Reason.VERIFY, Reason.LABEL, Reason.CONFLICT, Reason.SPLIT -> R.string.review_changed
            else -> R.string.review_missing
        }
        Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            val name = data.name.ifBlank { details.firstOrNull().orEmpty() }
            val remove = stringResource(R.string.action_delete)
            TextButton(onClick = delete, modifier = Modifier.semantics { contentDescription = "$remove $name" }) {
                Text(remove, color = MaterialTheme.colorScheme.error)
            }
            if (row.hasText) {
                val read = stringResource(R.string.action_open)
                OutlinedButton(onClick = open, modifier = Modifier.semantics { contentDescription = "$read $name" }) { Text(read) }
            }
        }
    }
}
