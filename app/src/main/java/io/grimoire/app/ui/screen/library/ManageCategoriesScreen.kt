package io.grimoire.app.ui.screen.library

import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.grimoire.app.R
import io.grimoire.app.data.local.entity.CategoryEntity
import sh.calvin.reorderable.ReorderableColumn
import sh.calvin.reorderable.ReorderableItem

/** [editingId] value while the row for a new category is open. Room ids start at 1. */
private const val NEW_CATEGORY_ID = 0L

/** Create, rename, hide, reorder and delete library categories. Names are edited in their row. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManageCategoriesScreen(
    onNavigateBack: () -> Unit,
    viewModel: ManageCategoriesViewModel = hiltViewModel(),
) {
    val categories by viewModel.categories.collectAsStateWithLifecycle()
    val isUnlocked by viewModel.isUnlocked.collectAsStateWithLifecycle()
    val hasPin by viewModel.hasPin.collectAsStateWithLifecycle()
    val canUnlockHidden by viewModel.canUnlockHidden.collectAsStateWithLifecycle()
    val biometricEnabled by viewModel.biometricEnabled.collectAsStateWithLifecycle()
    val deleted by viewModel.deleted.collectAsStateWithLifecycle()

    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var showUnlock by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    BackHandler(enabled = editingId != null) { editingId = null }

    val deletedMessage = deleted?.let { stringResource(R.string.library_category_deleted, it.category.name) }
    val undoLabel = stringResource(R.string.action_undo)
    LaunchedEffect(deleted) {
        val notice = deleted ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = deletedMessage.orEmpty(),
            actionLabel = undoLabel,
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) viewModel.undoDelete(notice)
        viewModel.deletedNoticeShown(notice)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.library_manage_categories)) },
            )
        },
    ) { padding ->
        // ReorderableColumn is not lazy, so the page scrolls as a whole. Dragging still
        // works: the handle starts the reorder, not the scroll.
        Column(
            Modifier
                .padding(padding)
                .imePadding()
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            ReorderableColumn(
                list = categories,
                onSettle = { from, to -> viewModel.move(from, to) },
                modifier = Modifier.fillMaxWidth(),
            ) { _, category, isDragging ->
                key(category.id) {
                    ReorderableItem {
                        if (editingId == category.id) {
                            CategoryNameField(
                                initial = category.name,
                                saveLabel = stringResource(R.string.library_rename_category),
                                onSave = { name ->
                                    if (name != category.name) viewModel.rename(category, name)
                                    editingId = null
                                },
                                onCancel = { editingId = null },
                            )
                        } else {
                            Surface(tonalElevation = if (isDragging) 4.dp else 0.dp) {
                                CategoryRow(
                                    category = category,
                                    // While categories are hidden, the unlock row below comes first.
                                    canHide = hasPin && !canUnlockHidden && !category.isDefault,
                                    onToggleHidden = {
                                        if (isUnlocked) viewModel.setHidden(category, !category.isHidden)
                                        else showUnlock = true
                                    },
                                    onRename = { editingId = category.id },
                                    onDelete = { viewModel.delete(category) },
                                    dragHandle = Modifier.draggableHandle(),
                                )
                            }
                        }
                    }
                }
            }
            if (editingId == NEW_CATEGORY_ID) {
                CategoryNameField(
                    initial = "",
                    saveLabel = stringResource(R.string.library_add_category),
                    onSave = { name ->
                        viewModel.add(name)
                        editingId = null
                    },
                    onCancel = { editingId = null },
                )
            } else {
                ActionRow(
                    label = stringResource(R.string.library_add_category),
                    onClick = { editingId = NEW_CATEGORY_ID },
                )
            }
            if (canUnlockHidden) {
                ActionRow(
                    label = stringResource(R.string.unlock_hidden_categories),
                    onClick = { showUnlock = true },
                )
            }
        }
    }

    if (showUnlock) {
        HiddenCategoriesUnlockDialog(
            biometricEnabled = biometricEnabled,
            onVerifyPin = viewModel::verifyAndUnlock,
            onUnlockedByBiometric = viewModel::unlockFromBiometric,
            onDismiss = { showUnlock = false },
        )
    }
}

@Composable
private fun CategoryRow(
    category: CategoryEntity,
    canHide: Boolean,
    onToggleHidden: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    dragHandle: Modifier,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(category.name) },
        leadingContent = {
            Icon(
                AppIcons.DragHandle,
                contentDescription = stringResource(R.string.library_drag_to_reorder),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = dragHandle
                    .size(40.dp)
                    .padding(8.dp),
            )
        },
        trailingContent = {
            Row {
                if (canHide) {
                    val label = stringResource(
                        if (category.isHidden) R.string.library_unhide_category else R.string.library_hide_category,
                    )
                    PlainTooltipIconButton(onClick = onToggleHidden, tooltip = label) {
                        Icon(
                            if (category.isHidden) AppIcons.VisibilityOff else AppIcons.Visibility,
                            contentDescription = label,
                        )
                    }
                }
                val renameLabel = stringResource(R.string.library_rename_category)
                PlainTooltipIconButton(onClick = onRename, tooltip = renameLabel) {
                    Icon(AppIcons.Edit, contentDescription = renameLabel)
                }
                if (!category.isDefault) {
                    val deleteLabel = stringResource(R.string.library_delete_category)
                    PlainTooltipIconButton(onClick = onDelete, tooltip = deleteLabel) {
                        Icon(
                            AppIcons.Delete,
                            contentDescription = deleteLabel,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
    )
}

/** A category's name being typed, in the place of its row. */
@Composable
private fun CategoryNameField(
    initial: String,
    saveLabel: String,
    onSave: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length)))
    }
    val name = value.text.trim()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val cancelLabel = stringResource(R.string.action_cancel)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text(stringResource(R.string.library_category_name)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { if (name.isNotEmpty()) onSave(name) }),
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester),
        )
        PlainTooltipIconButton(onClick = onCancel, tooltip = cancelLabel) {
            Icon(AppIcons.Close, contentDescription = cancelLabel)
        }
        PlainTooltipIconButton(onClick = { onSave(name) }, tooltip = saveLabel, enabled = name.isNotEmpty()) {
            Icon(AppIcons.Check, contentDescription = saveLabel)
        }
    }
}

@Composable
private fun ActionRow(label: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label, color = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
