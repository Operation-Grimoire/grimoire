package io.grimoire.app.ui.component

import io.grimoire.ui.component.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.grimoire.app.R
import io.grimoire.ui.icon.*

/**
 * Shown when a source asks for a human check the app couldn't pass on its own
 * (a Cloudflare challenge). Pair with [AutoRetryOnReturn]: coming back from the
 * website loads the page again, so there is no separate Retry.
 */
@Composable
internal fun CloudflareBlockedCard(
    sourceName: String,
    onOpenWebView: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(
            AppIcons.Shield,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.source_browse_cloudflare_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.source_browse_cloudflare_description, sourceName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onOpenWebView) {
            Icon(AppIcons.Language, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.action_open_in_webview))
        }
    }
}

/**
 * Fires [onRetry] when the user left this screen, for the website or anywhere else, and comes
 * back while [blocked] is still true. Entering the screen never triggers a retry.
 */
@Composable
internal fun AutoRetryOnReturn(blocked: () -> Boolean, onRetry: () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // Opening the in-app website page takes this screen out of the composition, so it is saved.
    val visit = rememberSaveable(saver = ScreenVisit.Saver) { ScreenVisit() }
    val currentBlocked by rememberUpdatedState(blocked)
    val currentOnRetry by rememberUpdatedState(onRetry)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (visit.isReturn(event) && currentBlocked()) currentOnRetry()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** Tells coming back to a screen from entering it. */
internal class ScreenVisit(private var left: Boolean = false) {
    fun isReturn(event: Lifecycle.Event): Boolean = when (event) {
        Lifecycle.Event.ON_PAUSE -> {
            left = true
            false
        }
        Lifecycle.Event.ON_RESUME -> left.also { left = false }
        else -> false
    }

    companion object {
        val Saver = Saver<ScreenVisit, Boolean>(save = { it.left }, restore = { ScreenVisit(it) })
    }
}
