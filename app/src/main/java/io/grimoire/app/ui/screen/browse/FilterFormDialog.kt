package io.grimoire.app.ui.screen.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.grimoire.app.R
import io.grimoire.app.ui.component.AppSearchField
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*

/** A picker that temporarily replaces the form inside [FilterFormDialog]. */
internal class FilterPickerPage(
    val title: String,
    val clearEnabled: Boolean,
    val onClear: () -> Unit,
    val content: @Composable (Modifier) -> Unit,
)

/**
 * Full-screen filter form. A large option list opens as a page inside the same
 * dialog, with a back arrow, so no dialog ever sits on top of another. Edits
 * belong to the caller and are committed only by Apply.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterFormDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    page: FilterPickerPage?,
    onClosePage: () -> Unit,
    confirmEnabled: Boolean = true,
    actions: @Composable () -> Unit = {},
    form: @Composable ColumnScope.() -> Unit,
) {
    // Held outside the page switch so returning from a picker keeps the position.
    val formScroll = rememberScrollState()
    val leave = if (page != null) onClosePage else onDismiss
    Dialog(
        onDismissRequest = leave,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        navigationIcon = {
                            val label = stringResource(if (page != null) R.string.action_back else R.string.action_close)
                            PlainTooltipIconButton(onClick = leave, tooltip = label) {
                                Icon(
                                    if (page != null) AppIcons.ArrowBack else AppIcons.Close,
                                    contentDescription = label,
                                )
                            }
                        },
                        title = { Text(page?.title ?: stringResource(R.string.source_browse_filters)) },
                        actions = {
                            if (page != null) {
                                TextButton(onClick = page.onClear, enabled = page.clearEnabled) {
                                    Text(stringResource(R.string.action_clear))
                                }
                            } else {
                                actions()
                                TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                                    Text(stringResource(R.string.action_apply))
                                }
                            }
                        },
                    )
                },
            ) { padding ->
                if (page != null) {
                    page.content(Modifier.padding(padding).fillMaxSize())
                } else {
                    Column(
                        Modifier
                            .padding(padding)
                            .verticalScroll(formScroll)
                            .padding(bottom = 24.dp),
                        content = form,
                    )
                }
            }
        }
    }
}

/** Search field over a lazy list of options, used as the body of a picker page. */
@Composable
internal fun <T> SearchableOptionList(
    options: List<T>,
    optionLabel: (T) -> String,
    optionKey: (T) -> Any,
    modifier: Modifier = Modifier,
    row: @Composable (T) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(search, options) {
        val q = search.trim()
        options.filter { q.isEmpty() || optionLabel(it).contains(q, ignoreCase = true) }
    }
    Column(modifier) {
        AppSearchField(
            value = search,
            onValueChange = { search = it },
            placeholder = stringResource(R.string.action_search),
        )
        if (filtered.isEmpty()) {
            Text(
                stringResource(R.string.source_filter_no_matches),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        }
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(filtered, key = optionKey) { row(it) }
        }
    }
}

/** Full-width checkbox row. */
@Composable
internal fun CheckOptionRow(
    name: String,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Spacer(Modifier.width(8.dp))
        Text(name, modifier = Modifier.weight(1f))
    }
}

/** Exclusive choice for more options, or longer labels, than a segmented row can fit. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> ChoiceDropdown(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: @Composable (T) -> String,
    modifier: Modifier = Modifier,
    fieldLabel: String? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
        modifier = modifier
            .fillMaxWidth()
            .padding(contentPadding),
    ) {
        OutlinedTextField(
            value = label(selected),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = fieldLabel?.let { { Text(it) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(label(option)) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    },
                )
            }
        }
    }
}
