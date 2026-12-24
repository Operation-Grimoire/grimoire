package io.grimoire.app.ui.screen.browse

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

/** One entry of the detail page's overflow menu. */
internal class OverflowItem(val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** The overflow menu: what changes read state, then everything else. */
@Composable
internal fun NovelOverflowMenu(
    readStateItems: List<OverflowItem>,
    otherItems: List<OverflowItem>,
    modifier: Modifier = Modifier,
) {
    if (readStateItems.isEmpty() && otherItems.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }

    @Composable
    fun Entry(item: OverflowItem) = DropdownMenuItem(
        text = { Text(item.label) },
        enabled = item.enabled,
        onClick = {
            expanded = false
            item.onClick()
        },
    )
    Box {
        val label = stringResource(R.string.action_more_actions)
        PlainTooltipIconButton(onClick = { expanded = true }, tooltip = label, modifier = modifier) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            readStateItems.forEach { Entry(it) }
            if (readStateItems.isNotEmpty() && otherItems.isNotEmpty()) HorizontalDivider()
            otherItems.forEach { Entry(it) }
        }
    }
}
