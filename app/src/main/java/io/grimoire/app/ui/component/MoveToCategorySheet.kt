package io.grimoire.app.ui.component

import io.grimoire.ui.icon.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlock
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlockButton
import io.grimoire.app.ui.screen.library.HiddenCategoriesUnlockForm
import io.grimoire.app.ui.screen.library.rememberHiddenCategoriesUnlockState

/**
 * Selection dialog for moving [count] novels to a category. Tap a row to apply. When
 * [showCurrent] is true, the row matching [currentCategoryId] (or the default category if it is
 * null) carries a check.
 *
 * Pass [onCreateCategory] to offer a thumb-reachable "New category" action at the bottom that
 * swaps this dialog in-place to the name prompt, creates the category, and picks it for the book.
 * Pass [unlock] while hidden categories are locked: the last row then swaps this dialog to the
 * PIN step and back, instead of stacking a second dialog on it.
 *
 * A dialog, not a bottom sheet: the list is lazy and height-capped, and it can
 * be opened from inside other sheets (the quick view) without stacking scrims.
 */
@Composable
fun MoveToCategorySheet(
    categories: List<CategoryEntity>,
    count: Int,
    onSelect: (Long?) -> Unit,
    onDismiss: () -> Unit,
    currentCategoryId: Long? = null,
    showCurrent: Boolean = false,
    unlock: HiddenCategoriesUnlock? = null,
    onCreateCategory: ((String) -> Unit)? = null,
) {
    var unlocking by rememberSaveable { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    if (unlocking && unlock != null) {
        val state = rememberHiddenCategoriesUnlockState(unlock, onUnlocked = { unlocking = false })
        AlertDialog(
            onDismissRequest = { unlocking = false },
            title = { Text(stringResource(R.string.unlock_hidden_categories)) },
            text = { HiddenCategoriesUnlockForm(state, unlock.biometricEnabled) },
            confirmButton = { HiddenCategoriesUnlockButton(state) },
            dismissButton = {
                TextButton(onClick = { unlocking = false }) { Text(stringResource(R.string.action_back)) }
            },
        )
        return
    }
    if (creating && onCreateCategory != null) {
        NewCategoryDialog(
            onCreate = { name ->
                creating = false
                onCreateCategory(name)
            },
            onDismiss = { creating = false },
        )
        return
    }

    MoveToCategoryListDialog(
        categories = categories,
        count = count,
        onSelect = onSelect,
        onDismiss = onDismiss,
        currentCategoryId = currentCategoryId,
        showCurrent = showCurrent,
        onUnlockClick = if (unlock != null) { { unlocking = true } } else null,
        onNewCategoryClick = if (onCreateCategory != null) { { creating = true } } else null,
    )
}

@Composable
internal fun MoveToCategoryListDialog(
    categories: List<CategoryEntity>,
    count: Int,
    onSelect: (Long?) -> Unit,
    onDismiss: () -> Unit,
    currentCategoryId: Long? = null,
    showCurrent: Boolean = false,
    onUnlockClick: (() -> Unit)? = null,
    onNewCategoryClick: (() -> Unit)? = null,
) {
    val currentCategoryLabel = stringResource(R.string.current_category)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_to_category_title)) },
        text = {
            Column {
                if (count > 1) {
                    Text(
                        text = pluralStringResource(R.plurals.novel_count, count, count),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LazyColumn(
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(max = 360.dp),
                ) {
                    items(categories, key = { it.id }) { cat ->
                        val targetId = if (cat.isDefault) null else cat.id
                        val isCurrent = showCurrent && (
                            if (cat.isDefault) currentCategoryId == null
                            else currentCategoryId == cat.id
                        )
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(cat.shownName()) },
                            trailingContent = if (isCurrent) {
                                {
                                    Icon(
                                        AppIcons.Check,
                                        contentDescription = currentCategoryLabel,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            } else null,
                            modifier = Modifier.clickable { onSelect(targetId) },
                        )
                    }
                    if (onUnlockClick != null) {
                        item(key = "unlock") {
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = Color.Transparent,
                                    headlineColor = MaterialTheme.colorScheme.primary,
                                ),
                                headlineContent = { Text(stringResource(R.string.unlock_hidden_categories)) },
                                modifier = Modifier.clickable(onClick = onUnlockClick),
                            )
                        }
                    }
                }
                if (onNewCategoryClick != null) {
                    HorizontalDivider()
                    ListItem(
                        colors = ListItemDefaults.colors(
                            containerColor = Color.Transparent,
                            headlineColor = MaterialTheme.colorScheme.primary,
                            leadingIconColor = MaterialTheme.colorScheme.primary,
                        ),
                        leadingContent = { Icon(AppIcons.Add, contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.library_new_category)) },
                        modifier = Modifier.clickable(onClick = onNewCategoryClick),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Stable
internal class NewCategoryFormState(
    initialName: String,
    private val onCreate: () -> (String) -> Unit,
) {
    var name by mutableStateOf(initialName)
        private set
    private var submitted by mutableStateOf(false)

    val trimmed: String get() = name.trim()
    val canSave: Boolean get() = trimmed.isNotEmpty() && !submitted

    fun onNameChange(value: String) {
        name = value
    }

    fun submit() {
        val value = trimmed
        if (value.isEmpty() || submitted) return
        submitted = true
        onCreate()(value)
    }

    companion object {
        fun saver(onCreate: () -> (String) -> Unit): Saver<NewCategoryFormState, String> =
            Saver(save = { it.name }, restore = { NewCategoryFormState(it, onCreate) })
    }
}

@Composable
internal fun rememberNewCategoryFormState(onCreate: (String) -> Unit): NewCategoryFormState {
    val currentOnCreate = rememberUpdatedState(onCreate)
    return rememberSaveable(saver = NewCategoryFormState.saver { currentOnCreate.value }) {
        NewCategoryFormState("", { currentOnCreate.value })
    }
}

@Composable
internal fun NewCategoryNameField(state: NewCategoryFormState) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    OutlinedTextField(
        value = state.name,
        onValueChange = state::onNameChange,
        label = { Text(stringResource(R.string.library_category_name)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { state.submit() }),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester),
    )
}

@Composable
internal fun NewCategorySaveButton(state: NewCategoryFormState) {
    TextButton(onClick = state::submit, enabled = state.canSave) {
        Text(stringResource(R.string.action_save))
    }
}

@Composable
internal fun NewCategoryBackButton(onDismiss: () -> Unit) {
    TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
}

@Composable
private fun NewCategoryDialog(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val state = rememberNewCategoryFormState(onCreate)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.library_new_category)) },
        text = { NewCategoryNameField(state) },
        confirmButton = { NewCategorySaveButton(state) },
        dismissButton = { NewCategoryBackButton(onDismiss) },
    )
}
