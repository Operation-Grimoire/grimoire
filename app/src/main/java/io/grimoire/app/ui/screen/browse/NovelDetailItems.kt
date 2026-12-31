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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.ui.icon.*

/** A failed load and the one button that can fix it. */
@Composable
internal fun DetailLoadError(
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    /** The page has the book and only something more is missing. */
    calm: Boolean = false,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            message,
            color = if (calm) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        TextButton(onClick = onAction) { Text(actionLabel) }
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
