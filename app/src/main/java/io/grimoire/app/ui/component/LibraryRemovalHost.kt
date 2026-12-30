package io.grimoire.app.ui.component

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.grimoire.app.R
import io.grimoire.app.data.library.LibraryAccess
import io.grimoire.app.data.library.LibraryRemoval
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.collectAsState
import io.grimoire.app.data.library.RemovalQuestion
import io.grimoire.app.data.library.RemovedNovels
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Removing novels from the library on one screen. [LibraryRemovalHost] shows its question and message. */
@HiltViewModel
class LibraryRemovalViewModel @Inject constructor(
    private val removal: LibraryRemoval,
    private val access: LibraryAccess,
) : ViewModel() {
    private var asking: Job? = null
    private val _question = MutableStateFlow<RemovalQuestion?>(null)
    val question: StateFlow<RemovalQuestion?> = _question.asStateFlow()

    val removed: StateFlow<RemovedNovels?> = removal.removed

    /** Takes [ids] out of the library, or asks first. */
    fun remove(ids: Set<Long>) {
        if (ids.isEmpty()) return
        cancel()
        asking = viewModelScope.launch {
            if (access.visibleIds(ids) != ids) return@launch
            val question = removal.question(ids)
            if (question == null) {
                access.ifVisible(ids) { removal.remove(ids, canUndo = true) }
            } else {
                // Keep watching even while the activity is stopped. Never revive an old question.
                access.watch(ids, requireFavorite = true).first { visible ->
                    _question.value = question.takeIf { visible }
                    !visible
                }
            }
        }
    }

    fun confirm() {
        val question = _question.value ?: return
        cancel()
        viewModelScope.launch {
            access.ifVisible(question.ids) { removal.remove(question.ids, canUndo = false) }
        }
    }

    fun cancel() {
        asking?.cancel()
        _question.value = null
    }

    fun undo(novels: RemovedNovels) {
        viewModelScope.launch { access.ifVisible(novels.ids, favorite = false) { removal.undo(novels) } }
    }

    suspend fun isCurrent(novels: RemovedNovels): Boolean = removal.isCurrent(novels)
    fun messageShown(novels: RemovedNovels) = removal.messageShown(novels)
}

/**
 * The question before an imported book leaves the library, and the message with Undo after any
 * novel did. A message cut short by leaving the screen shows again on the next screen that has
 * this, such as the library behind a novel's page.
 */
@Composable
fun LibraryRemovalHost(
    snackbarHostState: SnackbarHostState,
    onRemoved: (Set<Long>) -> Unit = {},
    viewModel: LibraryRemovalViewModel = hiltViewModel(),
) {
    val question by viewModel.question.collectAsState()
    val removed by viewModel.removed.collectAsStateWithLifecycle()
    question?.let { RemoveFromLibraryDialog(it, onConfirm = viewModel::confirm, onDismiss = viewModel::cancel) }

    val resources = LocalResources.current
    val currentOnRemoved by rememberUpdatedState(onRemoved)
    LaunchedEffect(removed) {
        val novels = removed ?: return@LaunchedEffect
        currentOnRemoved(novels.ids)
        if (viewModel.isCurrent(novels)) {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                if (novels.ids.size == 1) resources.getString(R.string.library_removed)
                else resources.getQuantityString(R.plurals.library_removed_novels, novels.ids.size, novels.ids.size),
                actionLabel = if (novels.canUndo) resources.getString(R.string.action_undo) else null,
                duration = if (novels.canUndo) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.undo(novels)
        }
        viewModel.messageShown(novels)
    }
}

@Composable
internal fun RemoveFromLibraryDialog(question: RemovalQuestion, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val title = question.title
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (title != null) stringResource(R.string.library_remove_title, title)
                else pluralStringResource(R.plurals.library_remove_novels_title, question.ids.size, question.ids.size),
            )
        },
        text = {
            Text(
                if (title != null) {
                    listOfNotNull(
                        stringResource(if (question.everywhere) R.string.library_remove_everywhere else R.string.library_remove_here),
                        if (question.fileStays) stringResource(R.string.library_remove_keeps_file) else null,
                    )
                } else {
                    listOfNotNull(
                        stringResource(R.string.library_remove_imported, question.imported),
                        stringResource(
                            if (question.everywhere) R.string.library_remove_novels_everywhere else R.string.library_remove_novels_here,
                        ),
                        if (question.fileStays) stringResource(R.string.library_remove_keeps_files) else null,
                    )
                }.joinToString(" "),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.action_remove), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
