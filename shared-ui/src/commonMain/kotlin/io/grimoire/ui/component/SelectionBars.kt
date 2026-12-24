package io.grimoire.ui.component

import io.grimoire.ui.resources.*
import io.grimoire.ui.icon.*
import androidx.compose.animation.AnimatedVisibility
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.BottomAppBarDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The one color of a selected row, on every list. */
@Composable
fun selectedRowColor(): Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionTopBar(
    count: Int,
    onClear: () -> Unit,
    onSelectAll: () -> Unit,
    modifier: Modifier = Modifier,
    /** True when [onSelectAll] would clear the selection, so the action says so. */
    allSelected: Boolean = false,
) {
    val clearSelectionLabel = stringResource(Res.string.action_clear_selection)
    val selectAllLabel = stringResource(
        if (allSelected) Res.string.action_deselect_all else Res.string.action_select_all,
    )
    TopAppBar(
        modifier = modifier,
        title = {
            Text(pluralStringResource(Res.plurals.selection_count, count, count), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        navigationIcon = {
            PlainTooltipIconButton(onClick = onClear, tooltip = clearSelectionLabel) {
                Icon(AppIcons.Close, contentDescription = clearSelectionLabel)
            }
        },
        actions = {
            TextButton(onClick = onSelectAll) { Text(selectAllLabel, maxLines = 1) }
        },
    )
}

/** The height of [LabeledBottomBar] while its labels fit, which is that of Material's bottom bar. */
val LabeledBottomBarHeight = 80.dp

/**
 * Bottom action bar that hosts [LabeledActionButton]s in a full-width row. Visibility animates
 * via [enter]/[exit] (callers can override to give each screen a distinct
 * slide), and [containerColor]/[contentColor] let the bar adopt non-default
 * theming (e.g. the reader's themed background). It is as high as Material's
 * bottom bar, and higher when the labels need it at a large text size.
 * [rowModifier] is for the bar without the system bar under it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LabeledBottomBar(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
    exit: ExitTransition = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
    containerColor: Color = BottomAppBarDefaults.containerColor,
    contentColor: Color = contentColorFor(containerColor),
    rowModifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = enter,
        exit = exit,
        modifier = modifier,
    ) {
        Surface(color = containerColor, contentColor = contentColor) {
            Box(
                modifier = Modifier
                    .windowInsetsPadding(BottomAppBarDefaults.windowInsets)
                    .then(rowModifier)
                    .fillMaxWidth()
                    .heightIn(min = LabeledBottomBarHeight)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                // The icons stay on one line when only some labels need two.
                Row(content = content)
            }
        }
    }
}

/** One action on the current selection, shown by [SelectionActionBar]. */
class SelectionAction(
    val label: String,
    val onClick: () -> Unit,
    /** Needed for an action in the bar; the overflow menu lists labels only. */
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
)

/**
 * Selection bar with up to three labeled actions and the rest in a "More" menu. Every action
 * keeps its place: pass one that does not apply as disabled instead of leaving it out, so a
 * change of selection never moves another action under the finger.
 */
@Composable
fun SelectionActionBar(
    visible: Boolean,
    actions: List<SelectionAction>,
    overflow: List<SelectionAction>,
    modifier: Modifier = Modifier,
    enter: EnterTransition = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
    exit: ExitTransition = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
) {
    LabeledBottomBar(visible = visible, modifier = modifier, enter = enter, exit = exit) {
        actions.forEach { action ->
            LabeledActionButton(
                icon = requireNotNull(action.icon) { "An action in the bar needs an icon" },
                label = action.label,
                onClick = action.onClick,
                enabled = action.enabled,
                tint = if (action.destructive) MaterialTheme.colorScheme.error else LocalContentColor.current,
            )
        }
        if (overflow.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                Row {
                    LabeledActionButton(
                        icon = AppIcons.MoreVert,
                        label = stringResource(Res.string.action_more),
                        onClick = { expanded = true },
                    )
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    overflow.forEach { action ->
                        DropdownMenuItem(
                            text = { Text(action.label) },
                            enabled = action.enabled,
                            onClick = {
                                expanded = false
                                action.onClick()
                            },
                            colors = if (action.destructive) {
                                MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error)
                            } else {
                                MenuDefaults.itemColors()
                            },
                        )
                    }
                }
            }
        }
    }
}
