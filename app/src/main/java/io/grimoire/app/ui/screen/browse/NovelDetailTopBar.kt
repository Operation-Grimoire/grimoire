package io.grimoire.app.ui.screen.browse

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import io.grimoire.app.R
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NovelDetailTopBar(
    title: String,
    showTitle: Boolean,
    onNavigateBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val barColor by animateColorAsState(
        targetValue = if (showTitle) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        label = "barColor",
    )
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = barColor),
        navigationIcon = { BackButton(onNavigateBack) },
        title = {
            AnimatedVisibility(visible = showTitle, enter = fadeIn(), exit = fadeOut()) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        actions = actions,
    )
}

/** Takes the place of the top bar while searching this novel's chapters. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChapterSearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    requestFocus: Boolean,
    onClose: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (requestFocus) focusRequester.requestFocus() }
    TopAppBar(
        navigationIcon = { BackButton(onClose) },
        title = {
            AppSearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = stringResource(R.string.novel_search_chapters),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        },
    )
}

@Composable
private fun BackButton(onClick: () -> Unit) {
    val label = stringResource(R.string.action_back)
    PlainTooltipIconButton(onClick = onClick, tooltip = label) {
        Icon(AppIcons.ArrowBack, contentDescription = label)
    }
}

/** Names the new-chapter options by which of them are on. */
@StringRes
internal fun newChaptersLabel(notificationsOn: Boolean, autoDownloadOn: Boolean): Int = when {
    notificationsOn && autoDownloadOn -> R.string.novel_notifications_auto_on
    notificationsOn -> R.string.novel_notifications_on
    autoDownloadOn -> R.string.novel_auto_download_on
    else -> R.string.novel_notifications_download
}
