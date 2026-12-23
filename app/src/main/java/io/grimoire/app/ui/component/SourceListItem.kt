package io.grimoire.app.ui.component

import io.grimoire.ui.component.*
import io.grimoire.ui.icon.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.app.R

/**
 * Shared source / extension row used by Browse home and Extensions. Renders the
 * extension icon, name (with an optional pin marker), a supporting slot, and a
 * trailing action slot. Supports tap + long-press (e.g. pin/unpin). Without an
 * [onClick] the row doesn't react to taps.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceListItem(
    name: String,
    lang: String,
    packageName: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    iconUrl: String? = null,
    installedVersionCode: Long? = null,
    pinned: Boolean = false,
    adult: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = if (selected) {
        ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    } else {
        ListItemDefaults.colors()
    }
    ListItem(
        colors = colors,
        headlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (pinned) {
                    Icon(
                        AppIcons.PushPin,
                        contentDescription = stringResource(R.string.source_pinned),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
                if (adult) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            "18+",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        },
        supportingContent = supporting,
        leadingContent = {
            ExtensionIcon(
                packageName = packageName,
                lang = lang,
                iconUrl = iconUrl,
                installedVersionCode = installedVersionCode,
            )
        },
        trailingContent = trailing,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                else Modifier,
            ),
    )
}

/** Stands in for a list of [SourceListItem] rows until the first scan ends. */
@Composable
internal fun SourceListSkeleton(modifier: Modifier = Modifier, rows: Int = 8) {
    val alpha = rememberShimmerAlpha()
    Column(modifier.fillMaxWidth()) {
        repeat(rows) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ShimmerBox(Modifier.size(40.dp), shape = MaterialTheme.shapes.small, alpha = alpha)
                ShimmerBox(Modifier.fillMaxWidth(0.5f).height(16.dp), alpha = alpha)
            }
        }
    }
}

/** What is missing from a list, with the one action that fixes it. */
@Composable
internal fun ListEmptyState(
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Column(
        modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null) {
            FilledTonalButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}
