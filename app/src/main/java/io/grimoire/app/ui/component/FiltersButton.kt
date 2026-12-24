package io.grimoire.app.ui.component

import io.grimoire.app.R
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.FilterList
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

/** The filter icon. A dot says that a filter is on. */
@Composable
internal fun FilterIcon(active: Boolean, contentDescription: String?) {
    BadgedBox(badge = { if (active) Badge() }) {
        Icon(AppIcons.FilterList, contentDescription = contentDescription)
    }
}

/** Opens the filters from a top bar, where the title needs the room a label would take. */
@Composable
internal fun FiltersButton(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.source_browse_filters)
    PlainTooltipIconButton(
        onClick = onClick,
        tooltip = label,
        modifier = modifier.semantics { selected = active },
    ) { FilterIcon(active, contentDescription = label) }
}
