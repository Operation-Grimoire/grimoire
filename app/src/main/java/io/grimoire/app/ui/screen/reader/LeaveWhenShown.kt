package io.grimoire.app.ui.screen.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed

/**
 * Runs [leave] once this page is the one shown. Under another page it is first composed as the
 * preview of the Back swipe, where a page cannot close itself yet: it would stay, and empty.
 */
@Composable
internal fun LeaveWhenShown(leave: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by rememberUpdatedState(leave)
    LaunchedEffect(lifecycle) {
        lifecycle.withResumed { }
        current()
    }
}
