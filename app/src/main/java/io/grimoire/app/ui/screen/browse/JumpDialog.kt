package io.grimoire.app.ui.screen.browse

import io.grimoire.ui.icon.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R

/** Asks where to go. [onJump] returns false when there is no such chapter, which keeps the dialog open. */
@Composable
internal fun JumpDialog(
    nextUnreadLabel: String?,
    onJumpToNextUnread: () -> Unit,
    onDismiss: () -> Unit,
    onJump: (Int) -> Boolean,
) {
    var input by remember { mutableStateOf("") }
    var notFound by remember { mutableStateOf(false) }
    val jump = { input.toIntOrNull()?.let { notFound = !onJump(it) } ?: Unit }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.novel_jump_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (nextUnreadLabel != null) {
                    AssistChip(
                        onClick = onJumpToNextUnread,
                        label = {
                            Text(
                                stringResource(R.string.novel_jump_next_unread, nextUnreadLabel),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(AppIcons.PlayArrow, contentDescription = null)
                        },
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it.filter { c -> c.isDigit() }
                        notFound = false
                    },
                    label = { Text(stringResource(R.string.novel_jump_chapter_number)) },
                    singleLine = true,
                    isError = notFound,
                    supportingText = if (notFound) {
                        { Text(stringResource(R.string.novel_jump_not_found, input)) }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { jump() }),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = jump,
                enabled = input.isNotBlank(),
            ) { Text(stringResource(R.string.novel_jump_action)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
