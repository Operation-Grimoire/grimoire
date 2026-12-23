package io.grimoire.app.ui.component.sheet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import io.grimoire.app.R

/** Include/exclude filter state for a [TriStateFilterRow]. */
enum class FilterTriState {
    ANY, INCLUDE, EXCLUDE;

    fun next(): FilterTriState = when (this) {
        ANY -> INCLUDE
        INCLUDE -> EXCLUDE
        EXCLUDE -> ANY
    }
}

/**
 * Full-width filter row: a three-state checkbox and name left, state label right. A tap
 * anywhere cycles Any (empty) → Include (checked) → Exclude (dash). One list of these
 * replaces separate include/exclude sections.
 */
@Composable
fun TriStateFilterRow(
    name: String,
    state: FilterTriState,
    onStateChange: (FilterTriState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val toggleState = when (state) {
        FilterTriState.ANY -> ToggleableState.Off
        FilterTriState.INCLUDE -> ToggleableState.On
        FilterTriState.EXCLUDE -> ToggleableState.Indeterminate
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .triStateToggleable(
                state = toggleState,
                role = Role.Checkbox,
                onClick = { onStateChange(state.next()) },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TriStateCheckbox(
            state = toggleState,
            // The row takes the tap.
            onClick = null,
            colors = CheckboxDefaults.colors(
                checkedColor = if (state == FilterTriState.EXCLUDE) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                checkmarkColor = if (state == FilterTriState.EXCLUDE) {
                    MaterialTheme.colorScheme.onError
                } else {
                    MaterialTheme.colorScheme.onPrimary
                },
            ),
        )
        Text(name, modifier = Modifier.weight(1f))
        Text(
            when (state) {
                FilterTriState.INCLUDE -> stringResource(R.string.source_filter_include)
                FilterTriState.EXCLUDE -> stringResource(R.string.source_filter_exclude)
                FilterTriState.ANY -> stringResource(R.string.source_filter_any)
            },
            style = MaterialTheme.typography.labelMedium,
            color = when (state) {
                FilterTriState.INCLUDE -> MaterialTheme.colorScheme.primary
                FilterTriState.EXCLUDE -> MaterialTheme.colorScheme.error
                FilterTriState.ANY -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}
