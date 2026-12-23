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
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.BottomAppBarDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The one color of a selected row, on every list. */
@Composable
fun selectedRowColor(): Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)

/** True while the hosting [TooltipBottomBar] is visible; lets buttons freeze weight during exit. */
val LocalActionBarVisible = staticCompositionLocalOf { true }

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
            Text(pluralStringResource(Res.plurals.selection_count, count, count))
        },
        navigationIcon = {
            PlainTooltipIconButton(onClick = onClear, tooltip = clearSelectionLabel) {
                Icon(AppIcons.Close, contentDescription = clearSelectionLabel)
            }
        },
        actions = {
            PlainTooltipIconButton(onClick = onSelectAll, tooltip = selectAllLabel) {
                Icon(if (allSelected) AppIcons.Deselect else AppIcons.SelectAll, contentDescription = selectAllLabel)
            }
        },
    )
}

/**
 * Bottom action bar that hosts [TooltipIconButton]s in a full-width row, so each
 * action can grow on long-press while siblings make room. Visibility animates
 * via [enter]/[exit] (callers can override to give each screen a distinct
 * slide), and [containerColor]/[contentColor] let the bar adopt non-default
 * theming (e.g. the reader's themed background).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TooltipBottomBar(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
    exit: ExitTransition = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
    containerColor: Color = BottomAppBarDefaults.containerColor,
    contentColor: Color = contentColorFor(containerColor),
    content: @Composable RowScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = enter,
        exit = exit,
        modifier = modifier,
    ) {
        BottomAppBar(
            containerColor = containerColor,
            contentColor = contentColor,
        ) {
            CompositionLocalProvider(LocalActionBarVisible provides visible) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    content = content,
                )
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
    TooltipBottomBar(visible = visible, modifier = modifier, enter = enter, exit = exit) {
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
