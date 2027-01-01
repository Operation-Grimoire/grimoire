package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.ui.component.ChapterRow
import io.grimoire.app.data.sync.KnownChapter
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListScope
import io.grimoire.ui.icon.*
import kotlinx.coroutines.flow.Flow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.SnackbarHostState
import androidx.compose.foundation.lazy.LazyListState

/** A failed load and the one button that can fix it. */
@Composable
internal fun DetailLoadError(
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            message,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        TextButton(onClick = onAction) { Text(actionLabel) }
    }
}

/**
 * A failed load on a page that has the book, so only something more is missing: one quiet row above
 * the chapter controls.
 */
@Composable
internal fun ChaptersLoadNote(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

/**
 * A pull that brought nothing answers at the bottom, unless [ChaptersLoadNote], which already says
 * why, is on the screen.
 */
@Composable
internal fun RefreshFailureSnackbar(failures: Flow<String>, listState: LazyListState, snackbar: SnackbarHostState) {
    LaunchedEffect(failures) {
        failures.collect { message ->
            // The note is laid out again with a frame after the load ends.
            repeat(2) { withFrameNanos {} }
            if (!listState.showsWhole(DetailItem.CHAPTERS_NOTE.name)) snackbar.showSnackbar(message)
        }
    }
}

/** Whether all of the item is in view, above what floats at the bottom. */
private fun LazyListState.showsWhole(key: Any) = layoutInfo.let { list ->
    list.visibleItemsInfo.any {
        it.key == key && it.offset >= 0 && it.offset + it.size <= list.viewportEndOffset - list.afterContentPadding
    }
}

/** Downloads a source's whole-book EPUB. Quiet once there is a book, when reading is the main action. */
@Composable
internal fun EpubDownloadItem(
    state: BookDownloadState,
    hasBook: Boolean,
    primary: Boolean,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    note: String? = null,
) {
    val downloading = state is BookDownloadState.Downloading
    val label = stringResource(
        when {
            downloading -> R.string.novel_downloading
            hasBook -> R.string.novel_redownload_epub
            else -> R.string.novel_download_epub
        },
    )
    val content: @Composable RowScope.() -> Unit = {
        if (downloading) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
        } else {
            Icon(AppIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (hasBook && !primary) {
            OutlinedButton(onClick = onDownload, enabled = !downloading, content = content)
        } else {
            Button(onClick = onDownload, enabled = !downloading, modifier = Modifier.fillMaxWidth(), content = content)
        }
        if (note != null) {
            Text(
                note,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Heading),
                textAlign = TextAlign.Center,
            )
        }
        if (state is BookDownloadState.Error) {
            Text(
                state.message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Shown while signed out of a source that has locked chapters here. */
@Composable
internal fun LockedChaptersBanner(sourceName: String, onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.novel_locked_login_banner, sourceName),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onSignIn) { Text(stringResource(R.string.novel_log_in)) }
        }
    }
}

/** How many of the account's chapters stand on the page until all are asked for. */
internal const val ACCOUNT_CHAPTERS_SHOWN = 10

/**
 * The part of [chapters] that stands on the page before all are asked for: the furthest ones, or,
 * when the reader's place is further back, those around it.
 */
internal fun shortAccountList(chapters: List<KnownChapter>): List<KnownChapter> {
    val last = chapters.size - ACCOUNT_CHAPTERS_SHOWN
    if (last <= 0) return chapters
    val place = chapters.indexOfFirst { it.isPlace }
    // The place with the chapter after it, and before them what led there.
    val from = if (place < 0 || place >= last) last else (place - (ACCOUNT_CHAPTERS_SHOWN - 2)).coerceAtLeast(0)
    return chapters.subList(from, from + ACCOUNT_CHAPTERS_SHOWN)
}

/**
 * The chapters the account knows of a book whose source is not installed here: those read or marked
 * on another device. They cannot be opened, so a tap offers the source.
 *
 * [chapters] are in reading order and are shown in the order of the book's list, [newestFirst] or not.
 * A long list shows only [shortAccountList] until [expanded].
 */
internal fun LazyListScope.accountChapterItems(
    chapters: List<KnownChapter>,
    newestFirst: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
) {
    if (chapters.isEmpty()) return
    val long = chapters.size > ACCOUNT_CHAPTERS_SHOWN
    val inOrder = if (expanded) chapters else shortAccountList(chapters)
    val shown = if (newestFirst) inOrder.asReversed() else inOrder
    item(key = "account_chapters") {
        Text(
            stringResource(R.string.novel_account_chapters),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    if (long) item(key = "account_chapters_all") {
        TextButton(onClick = onToggle, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text(
                if (expanded) stringResource(R.string.nu_show_less)
                else stringResource(R.string.nu_show_all, chapters.size),
            )
        }
    }
    items(shown, key = { "account:${it.url}" }) { chapter ->
        ChapterRow(
            name = chapter.title
                ?: stringResource(R.string.novel_chapter_number, chapter.number?.let(::chapterNumberText).orEmpty()),
            uploadDate = 0L,
            read = chapter.read,
            readProgress = chapter.progress,
            locked = false,
            selected = false,
            onClick = onClick,
        )
    }
}

private fun chapterNumberText(number: Float): String =
    if (number % 1f == 0f) number.toInt().toString() else number.toString()
