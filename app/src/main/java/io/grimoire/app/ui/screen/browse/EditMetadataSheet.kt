package io.grimoire.app.ui.screen.browse

import io.grimoire.ui.icon.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.annotation.StringRes
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.ui.component.localizedDisplayName
import io.grimoire.app.R
import io.grimoire.app.ui.component.dialog.FullScreenDialog
import io.grimoire.ui.component.sheet.SheetTitle
import sh.calvin.reorderable.ReorderableColumn

/** A single novel-metadata field that can be overridden (#152). */
internal enum class EditableField(@param:StringRes val labelRes: Int) {
    TITLE(R.string.novel_edit_field_title),
    AUTHOR(R.string.novel_edit_field_author),
    STATUS(R.string.novel_edit_field_status),
    GENRES(R.string.novel_edit_field_genres),
    DESCRIPTION(R.string.novel_edit_field_description),
}

/** Lists the fields that can be edited; picking one opens its [MetadataFieldEditSheet]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditDetailsSheet(onPick: (EditableField) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetTitle(stringResource(R.string.novel_edit_details))
            EditableField.entries.forEach { field ->
                ListItem(
                    headlineContent = { Text(stringResource(field.labelRes)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onPick(field) },
                )
            }
        }
    }
}

/**
 * Edits ONE metadata field at a time in a full-screen dialog (opened from Edit details, by
 * long-pressing the field, or by tapping its override indicator). "Reset to source" clears the override
 * for this field; saving a value equal to the source also clears it. Other fields and the
 * cover override are passed through untouched. X/back cancels; only Save commits.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MetadataFieldEditSheet(
    field: EditableField,
    source: Novel,
    overrides: NovelOverrides,
    onSave: (NovelOverrides) -> Unit,
    onDismiss: () -> Unit,
) {
    run {
        var text by remember {
            mutableStateOf(
                when (field) {
                    EditableField.TITLE -> overrides.title ?: source.title
                    EditableField.AUTHOR -> overrides.author ?: source.author.orEmpty()
                    EditableField.DESCRIPTION -> overrides.description ?: source.description.orEmpty()
                    EditableField.GENRES -> (overrides.genres ?: source.genres).joinToString(", ")
                    EditableField.STATUS -> ""
                },
            )
        }
        var status by remember { mutableStateOf(overrides.status ?: source.status) }
        val genreList = remember { mutableStateListOf<String>().apply { addAll(overrides.genres ?: source.genres) } }

        val isOverridden = when (field) {
            EditableField.TITLE -> overrides.title != null
            EditableField.AUTHOR -> overrides.author != null
            EditableField.DESCRIPTION -> overrides.description != null
            EditableField.GENRES -> overrides.genres != null
            EditableField.STATUS -> overrides.status != null
        }

        fun overridesWithEdit(): NovelOverrides = when (field) {
            EditableField.TITLE -> overrides.copy(title = text.trim().takeIf { it != source.title })
            EditableField.AUTHOR -> overrides.copy(author = text.trim().takeIf { it != source.author.orEmpty() })
            EditableField.DESCRIPTION -> overrides.copy(description = text.trim().takeIf { it != source.description.orEmpty() })
            EditableField.GENRES -> overrides.copy(genres = genreList.toList().takeIf { it != source.genres })
            EditableField.STATUS -> overrides.copy(status = status.takeIf { it != source.status })
        }

        fun overridesWithReset(): NovelOverrides = when (field) {
            EditableField.TITLE -> overrides.copy(title = null)
            EditableField.AUTHOR -> overrides.copy(author = null)
            EditableField.DESCRIPTION -> overrides.copy(description = null)
            EditableField.GENRES -> overrides.copy(genres = null)
            EditableField.STATUS -> overrides.copy(status = null)
        }

        val fieldLabel = stringResource(field.labelRes)
        FullScreenDialog(
            title = stringResource(R.string.novel_edit_details),
            onDismiss = onDismiss,
            confirmLabel = stringResource(R.string.action_save),
            onConfirm = { onSave(overridesWithEdit()); onDismiss() },
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
            when (field) {
                EditableField.STATUS -> ChoiceDropdown(
                    options = NovelStatus.entries,
                    selected = status,
                    onSelect = { status = it },
                    label = { it.localizedDisplayName() },
                    fieldLabel = fieldLabel,
                    contentPadding = PaddingValues(0.dp),
                )
                EditableField.GENRES -> GenreListEditor(genreList)
                else -> OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(fieldLabel) },
                    singleLine = field == EditableField.TITLE || field == EditableField.AUTHOR,
                    minLines = if (field == EditableField.DESCRIPTION) 4 else 1,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (isOverridden) {
                TextButton(onClick = { onSave(overridesWithReset()); onDismiss() }) {
                    Text(stringResource(R.string.novel_edit_reset_to_source))
                }
            }
            }
        }
    }
}

private fun parseGenres(raw: String): List<String> =
    raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }

/**
 * Editable genre list: add via the text field (comma-separated input is split),
 * remove with the trailing X, and drag-reorder via the handle (sh.calvin.reorderable
 * [ReorderableColumn], suited to this short non-lazy list inside a scrolling sheet).
 * Operates directly on the [genres] snapshot list owned by the sheet.
 */
@Composable
private fun GenreListEditor(genres: SnapshotStateList<String>) {
    var newGenre by remember { mutableStateOf("") }

    fun addGenres() {
        parseGenres(newGenre).forEach { g ->
            if (genres.none { it.equals(g, ignoreCase = true) }) genres.add(g)
        }
        newGenre = ""
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (genres.isEmpty()) {
            Text(
                stringResource(R.string.novel_edit_no_genres),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ReorderableColumn(
            list = genres.toList(),
            onSettle = { from, to -> genres.add(to, genres.removeAt(from)) },
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { _, genre, isDragging ->
            key(genre) {
                ReorderableItem {
                    Surface(
                        tonalElevation = if (isDragging) 4.dp else 0.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                AppIcons.DragHandle,
                                contentDescription = stringResource(R.string.novel_edit_drag_to_reorder),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .draggableHandle()
                                    .size(40.dp)
                                    .padding(8.dp),
                            )
                            Text(genre, modifier = Modifier.weight(1f))
                            val remove = stringResource(R.string.novel_edit_remove_genre, genre)
                            TextButton(
                                onClick = { genres.remove(genre) },
                                modifier = Modifier.semantics { contentDescription = remove },
                            ) { Text(stringResource(R.string.action_remove)) }
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newGenre,
                onValueChange = { newGenre = it },
                label = { Text(stringResource(R.string.novel_edit_add_genre)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { addGenres() }),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { addGenres() }, enabled = newGenre.isNotBlank()) { Text(stringResource(R.string.action_add)) }
        }
    }
}
