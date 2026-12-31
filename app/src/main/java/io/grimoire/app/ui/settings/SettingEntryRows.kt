package io.grimoire.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.KeyboardArrowRight

/** The name of this entry. Pages take it from here, so search always knows a row by its name. */
internal val SettingEntry.titleText: String
    @Composable get() = stringResource(title)

/**
 * A row that opens another page. [value] is its state now, such as "Dark" or "1.9 MB", on the
 * row's one line, so rows with and without it are equally high. Leave it null while it is still
 * loading. [valueDescription] is what a screen reader says when [value] alone is too short, such
 * as "Runs every 12 hours" for "12 hours".
 */
@Composable
internal fun SettingsNavRow(
    entry: SettingEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    value: String? = null,
    valueDescription: String? = null,
    valueIsError: Boolean = false,
    /** Lower on a page that has to fit a short phone; never below what a finger needs. */
    minHeight: Dp = ROW_HEIGHT,
) {
    EntryRow(entry, icon, value, valueDescription, valueIsError, modifier.settingAnchor(entry).clickable(onClick = onClick), minHeight) {
        Icon(
            AppIcons.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** A link with a notice that needs to wrap below the title, even on a narrow screen. */
@Composable
internal fun SettingsNoticeRow(entry: SettingEntry, notice: String, icon: ImageVector, onClick: () -> Unit) {
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(entry.titleText) },
        supportingContent = { Text(notice) },
        trailingContent = { Icon(AppIcons.KeyboardArrowRight, contentDescription = null) },
        modifier = Modifier.settingAnchor(entry).clickable(onClick = onClick),
    )
}

/** A setting changed in a dialog, or one that only shows its [value]. */
@Composable
internal fun SettingsValueRow(
    entry: SettingEntry,
    value: String?,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    valueDescription: String? = null,
    valueIsError: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val action = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier.semantics(mergeDescendants = true) {}
    EntryRow(entry, icon, value, valueDescription, valueIsError, modifier.settingAnchor(entry).then(action))
}

/** An on/off setting. The whole row toggles it. */
@Composable
internal fun SettingsSwitchRow(
    entry: SettingEntry,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleIsError: Boolean = false,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    ListItem(
        leadingContent = icon?.let { { Icon(it, contentDescription = null) } },
        headlineContent = { Text(entry.titleText) },
        supportingContent = subtitle?.let {
            {
                Text(
                    it,
                    color = if (subtitleIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = modifier.settingAnchor(entry).toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
    )
}

@Composable
private fun EntryRow(
    entry: SettingEntry,
    icon: ImageVector?,
    value: String?,
    valueDescription: String?,
    valueIsError: Boolean,
    modifier: Modifier,
    minHeight: Dp = ROW_HEIGHT,
    end: @Composable () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().heightIn(min = minHeight).padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        if (icon != null) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 16.dp),
            )
        }
        TitleAndValue(
            title = { Text(entry.titleText, style = MaterialTheme.typography.bodyLarge) },
            value = {
                if (value != null) {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (valueIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (valueDescription == null) {
                            Modifier
                        } else {
                            Modifier.semantics { contentDescription = valueDescription }
                        },
                    )
                }
            },
            modifier = Modifier.weight(1f),
        )
        end()
    }
}

/**
 * The title takes the width it needs and the value the rest, so the value shortens first. A title
 * that would leave the value no room at all wraps, which still fits in [ROW_HEIGHT].
 */
@Composable
private fun TitleAndValue(title: @Composable () -> Unit, value: @Composable () -> Unit, modifier: Modifier = Modifier) {
    Layout(contents = listOf(title, value), modifier = modifier) { (titles, values), constraints ->
        val width = constraints.maxWidth
        val valueMeasurable = values.firstOrNull()
        val gap = if (valueMeasurable == null) 0 else VALUE_GAP.roundToPx()
        val reserved = valueMeasurable?.maxIntrinsicWidth(constraints.maxHeight)?.coerceAtMost(VALUE_MIN_WIDTH.roundToPx()) ?: 0
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val titlePlaceable = titles.single().measure(loose.copy(maxWidth = (width - reserved - gap).coerceAtLeast(0)))
        val valuePlaceable = valueMeasurable
            ?.measure(loose.copy(maxWidth = (width - titlePlaceable.width - gap).coerceAtLeast(0)))
        val height = maxOf(constraints.minHeight, titlePlaceable.height, valuePlaceable?.height ?: 0)
        layout(width, height) {
            titlePlaceable.placeRelative(0, (height - titlePlaceable.height) / 2)
            valuePlaceable?.placeRelative(width - valuePlaceable.width, (height - valuePlaceable.height) / 2)
        }
    }
}

private val ROW_HEIGHT = 56.dp
private val VALUE_GAP = 16.dp

/** Room for a short word like "Off", or the start of a longer one. */
private val VALUE_MIN_WIDTH = 48.dp
