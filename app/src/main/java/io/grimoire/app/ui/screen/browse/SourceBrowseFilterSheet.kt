package io.grimoire.app.ui.screen.browse

import io.grimoire.ui.icon.*
import androidx.compose.foundation.clickable
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.grimoire.api.model.filter.Filter
import io.grimoire.app.ui.component.sheet.FilterTriState
import io.grimoire.app.ui.component.sheet.TriStateFilterRow
import io.grimoire.app.R
import io.grimoire.ui.component.sheet.MultiSelectSummaryRow
import io.grimoire.ui.component.sheet.TriStateSummaryRow

@Composable
internal fun FilterSheet(
    filters: List<Filter<*>>,
    loadState: FilterLoadState,
    showSearchField: Boolean,
    initialQuery: String,
    onLoad: () -> Unit,
    onApply: (List<Filter<*>>, String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Edited states live alongside the filter list so Cancel doesn't mutate the
    // source. A Group's entry is a *copy* of its children's states (the children
    // themselves are shared with the VM), so group edits stay cancellable too.
    val edited = remember(filters) {
        mutableStateMapOf<Int, Any?>().apply {
            filters.forEachIndexed { i, f ->
                put(
                    i,
                    if (f is Filter.Group<*>) f.childFilters().map { it.state } else f.state,
                )
            }
        }
    }
    // Seed from the active query so applying filters doesn't wipe a search the
    // user already ran (only shown for sources that search with filters).
    var sheetQuery by remember(filters) { mutableStateOf(initialQuery) }

    val canApply = loadState is FilterLoadState.Ready || loadState is FilterLoadState.Loaded
    val canReload = loadState is FilterLoadState.Loaded || loadState is FilterLoadState.Error

    // Sources that build their options from the site start loading as soon as the
    // form opens; Retry stays for failures.
    LaunchedEffect(Unit) {
        if (loadState is FilterLoadState.NeedsLoad) onLoad()
    }

    var openGroup by remember(filters) { mutableStateOf<Int?>(null) }
    val page = openGroup?.let { i ->
        (filters.getOrNull(i) as? Filter.Group<*>)?.let { group ->
            filterGroupPage(
                group = group,
                states = edited[i] as? List<*>,
                onStatesChange = { edited[i] = it },
            )
        }
    }

    FilterFormDialog(
        onDismiss = onDismiss,
        page = page,
        onClosePage = { openGroup = null },
        confirmEnabled = canApply,
        onConfirm = {
            @Suppress("UNCHECKED_CAST")
            filters.forEachIndexed { i, f ->
                if (f is Filter.Group<*>) {
                    val states = edited[i] as? List<*> ?: return@forEachIndexed
                    f.childFilters().forEachIndexed { j, child ->
                        if (j < states.size) (child as Filter<Any?>).state = states[j]
                    }
                } else {
                    (f as Filter<Any?>).state = edited[i]
                }
            }
            onApply(filters, sheetQuery)
        },
        actions = {
            if (canReload) {
                PlainTooltipIconButton(onClick = onLoad, tooltip = stringResource(R.string.source_filters_reload)) {
                    Icon(AppIcons.Refresh, contentDescription = stringResource(R.string.source_filters_reload))
                }
            }
        },
    ) {
        FilterLoadHeader(loadState, onLoad)

        if (loadState !is FilterLoadState.NeedsLoad && loadState !is FilterLoadState.Loading) {
            if (showSearchField) {
                OutlinedTextField(
                    value = sheetQuery,
                    onValueChange = { sheetQuery = it },
                    label = { Text(stringResource(R.string.action_search)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            filters.forEachIndexed { i, filter ->
                FilterItem(
                    filter = filter,
                    state = edited[i],
                    onStateChange = { edited[i] = it },
                    onOpenGroup = { openGroup = i },
                )
            }
        }
    }
}

@Composable
private fun FilterLoadHeader(state: FilterLoadState, onLoad: () -> Unit) {
    when (state) {
        FilterLoadState.NeedsLoad, FilterLoadState.Loading -> {
            val loading = stringResource(R.string.source_filters_loading)
            // Rows the height of a dropdown, where the filters will appear.
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clearAndSetSemantics { contentDescription = loading },
            ) {
                repeat(LOADING_FILTER_ROWS) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .height(56.dp),
                    ) {}
                }
            }
        }
        is FilterLoadState.Error -> Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                state.message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onLoad) { Text(stringResource(R.string.action_retry)) }
        }
        else -> Unit
    }
}

@Composable
private fun FilterItem(
    filter: Filter<*>,
    state: Any?,
    onStateChange: (Any?) -> Unit,
    onOpenGroup: () -> Unit,
) {
    when (filter) {
        is Filter.Header -> Text(
            filter.name,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        is Filter.Separator -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
        is Filter.Text -> {
            val current = state as? String ?: ""
            OutlinedTextField(
                value = current,
                onValueChange = onStateChange,
                label = { Text(filter.name) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        is Filter.CheckBox -> {
            val checked = state as? Boolean ?: false
            CheckOptionRow(name = filter.name, checked = checked, onToggle = { onStateChange(!checked) })
        }
        is Filter.TriState -> {
            val current = state as? Int ?: Filter.TriState.STATE_IGNORE
            TriStateFilterRow(
                name = filter.name,
                state = current.toFilterTriState(),
                onStateChange = { onStateChange(it.toTriStateInt()) },
            )
        }
        is Filter.Select<*> -> {
            val selected = (state as? Int ?: 0).coerceIn(0, (filter.values.size - 1).coerceAtLeast(0))
            ChoiceDropdown(
                options = filter.values.indices.toList(),
                selected = selected,
                onSelect = { onStateChange(it) },
                label = { filter.values.getOrNull(it)?.toString().orEmpty() },
                fieldLabel = filter.name,
            )
        }
        is Filter.Sort -> {
            val current = state as? Filter.Sort.Selection
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(filter.name, style = MaterialTheme.typography.bodyMedium)
                filter.values.forEachIndexed { i, value ->
                    val isSelected = current?.index == i
                    val select = { onStateChange(nextSortSelection(current, i)) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = select)
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = select,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(value, modifier = Modifier.weight(1f))
                        if (isSelected) {
                            Text(
                                stringResource(
                                    if (current!!.ascending) R.string.nu_ascending else R.string.nu_descending,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                }
            }
        }
        is Filter.Group<*> -> {
            // Children stay identity-stable for the screen's lifetime; only
            // their `state` mutates, so derive the list once.
            val children = remember(filter) { filter.childFilters() }
            // `state` here is the sheet's edited copy of the children's states,
            // index-aligned with [children] — never the live child objects.
            val states = (state as? List<*>).orEmpty()
            val excluded = children.indices.count {
                children[it] is Filter.TriState && states.getOrNull(it) == Filter.TriState.STATE_EXCLUDE
            }
            val selected = children.indices.count { isSelectedChild(children[it], states.getOrNull(it)) }
            if (excluded > 0) {
                TriStateSummaryRow(
                    title = filter.name,
                    includedCount = selected - excluded,
                    excludedCount = excluded,
                    onClick = onOpenGroup,
                )
            } else {
                MultiSelectSummaryRow(title = filter.name, selectedCount = selected, onClick = onOpenGroup)
            }
        }
    }
}

/** Picking the current sort order again reverses it; picking another starts descending. */
internal fun nextSortSelection(current: Filter.Sort.Selection?, index: Int): Filter.Sort.Selection =
    if (current?.index == index) Filter.Sort.Selection(index, !current.ascending)
    else Filter.Sort.Selection(index, false)

/**
 * Picker page for the children of a [Filter.Group]. Each row follows the
 * child's runtime type: a [Filter.CheckBox] holds a Boolean and a
 * [Filter.TriState] an Int, and mixing them up crashes the source with a
 * ClassCastException. The children supply names and types only; edits go
 * through [onStatesChange] so closing the form without Apply discards them.
 */
private fun filterGroupPage(
    group: Filter.Group<*>,
    states: List<*>?,
    onStatesChange: (List<Any?>) -> Unit,
): FilterPickerPage {
    val children = group.childFilters()
    fun stateAt(i: Int): Any? = states?.getOrNull(i) ?: children[i].state
    fun changeAt(i: Int, value: Any?) = onStatesChange(children.indices.map { if (it == i) value else stateAt(it) })
    return FilterPickerPage(
        title = group.name,
        clearEnabled = children.indices.any { isSelectedChild(children[it], stateAt(it)) },
        onClear = {
            onStatesChange(
                children.map { child ->
                    when (child) {
                        is Filter.CheckBox -> false
                        is Filter.TriState -> Filter.TriState.STATE_IGNORE
                        else -> child.state
                    }
                },
            )
        },
    ) { modifier ->
        SearchableOptionList(
            // Other Filter subtypes (Text, Select, …) inside a Group aren't
            // meaningful — skip rather than guess.
            options = children.indices.filter { children[it] is Filter.CheckBox || children[it] is Filter.TriState },
            optionLabel = { children[it].name },
            optionKey = { it },
            modifier = modifier,
        ) { i ->
            if (children[i] is Filter.CheckBox) {
                val checked = stateAt(i) as? Boolean ?: false
                CheckOptionRow(name = children[i].name, checked = checked, onToggle = { changeAt(i, !checked) })
            } else {
                TriStateFilterRow(
                    name = children[i].name,
                    state = (stateAt(i) as? Int ?: Filter.TriState.STATE_IGNORE).toFilterTriState(),
                    onStateChange = { changeAt(i, it.toTriStateInt()) },
                )
            }
        }
    }
}

private fun isSelectedChild(child: Filter<*>, state: Any?): Boolean = when (child) {
    is Filter.TriState -> (state as? Int ?: Filter.TriState.STATE_IGNORE) != Filter.TriState.STATE_IGNORE
    is Filter.CheckBox -> state as? Boolean ?: false
    else -> false
}

private const val LOADING_FILTER_ROWS = 5

/** The live child filters of a [Filter.Group] (shared with the VM — read-only here). */
private fun Filter.Group<*>.childFilters(): List<Filter<*>> =
    (state as? List<*>).orEmpty().filterIsInstance<Filter<*>>()

internal fun Int.toFilterTriState(): FilterTriState = when (this) {
    Filter.TriState.STATE_INCLUDE -> FilterTriState.INCLUDE
    Filter.TriState.STATE_EXCLUDE -> FilterTriState.EXCLUDE
    else -> FilterTriState.ANY
}

internal fun FilterTriState.toTriStateInt(): Int = when (this) {
    FilterTriState.INCLUDE -> Filter.TriState.STATE_INCLUDE
    FilterTriState.EXCLUDE -> Filter.TriState.STATE_EXCLUDE
    FilterTriState.ANY -> Filter.TriState.STATE_IGNORE
}
