package io.grimoire.app.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.MoreVert

class MenuAction(val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

/**
 * The menu at the end of an app bar or a row, for actions that no icon explains. Leave out an
 * action that does not apply by passing null. What belongs to the page comes first, then
 * "Open website", then "Source settings".
 */
@Composable
internal fun ActionsMenu(vararg actions: MenuAction?, modifier: Modifier = Modifier) =
    ActionsMenu(listOf(actions.filterNotNull()), modifier)

/** [ActionsMenu] with a line between the [groups]. Shows nothing when there is no action at all. */
@Composable
internal fun ActionsMenu(groups: List<List<MenuAction>>, modifier: Modifier = Modifier) {
    val shown = groups.filter { it.isNotEmpty() }
    if (shown.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.action_more_actions)
    Box {
        PlainTooltipIconButton(onClick = { open = true }, tooltip = label, modifier = modifier) {
            Icon(AppIcons.MoreVert, contentDescription = label)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            shown.forEachIndexed { index, actions ->
                if (index > 0) HorizontalDivider()
                for (action in actions) {
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        enabled = action.enabled,
                        onClick = { open = false; action.onClick() },
                    )
                }
            }
        }
    }
}
