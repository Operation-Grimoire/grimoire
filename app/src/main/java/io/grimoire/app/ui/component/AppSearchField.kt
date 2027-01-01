package io.grimoire.app.ui.component

import io.grimoire.ui.component.*
import io.grimoire.app.R
import io.grimoire.ui.icon.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxWidth
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue

/**
 * The app-wide search input: a borderless single-line field with a leading
 * search icon and a clear (✕) button that appears once there's text. Used by
 * every search screen so they look and behave the same.
 *
 * @param onSearch invoked when the user submits from the keyboard (the soft
 *   keyboard is dismissed automatically beforehand).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    placeholder: String = stringResource(R.string.action_search),
    onSearch: () -> Unit = {},
    showLeadingIcon: Boolean = true,
    saveState: Boolean = true,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val saveEnabled by rememberUpdatedState(saveState)
    // Keep the IME's composing range until it commits the word, including during rotation.
    // Private searches disable state saving so typed text is never written to Compose's Bundle.
    var edit by rememberSaveable(
        stateSaver = Saver<TextFieldValue, Any>(
            save = { if (saveEnabled) with(TextFieldValue.Saver) { save(it) } else null },
            restore = { TextFieldValue.Saver.restore(it) ?: TextFieldValue("", TextRange.Zero) },
        ),
    ) {
        mutableStateOf(TextFieldValue(value, TextRange(value.length)))
    }
    val field = if (edit.text == value) edit else TextFieldValue(value, TextRange(value.length))
    if (field != edit) SideEffect { edit = field }
    // Continue typing after rotation, but leave a dismissed keyboard closed.
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    // Navigation saves a page too. Only a recreation of the activity should
    // reopen the keyboard, even if the user rotates while on the next page.
    val activity = LocalContext.current as? android.app.Activity
    var editing by rememberSaveable(
        stateSaver = Saver(save = { it && saveEnabled && activity?.isChangingConfigurations == true }, restore = { it }),
    ) { mutableStateOf(false) }
    val resumeEditing = remember { editing }
    val imeVisible = WindowInsets.isImeVisible
    SideEffect { editing = focused && imeVisible }
    if (resumeEditing) LaunchedEffect(Unit) { focus.requestFocus() }

    OutlinedTextField(
        value = field,
        onValueChange = { newValue ->
            edit = newValue
            if (newValue.text != value) onValueChange(newValue.text)
        },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
        leadingIcon = if (showLeadingIcon) {
            { Icon(AppIcons.Search, contentDescription = null) }
        } else null,
        trailingIcon = {
            if (value.isNotEmpty()) {
                val clearLabel = stringResource(R.string.action_clear_search)
                PlainTooltipIconButton(onClick = { onValueChange("") }, tooltip = clearLabel) {
                    Icon(AppIcons.Clear, contentDescription = clearLabel)
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
            keyboard?.hide()
            onSearch()
        }),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = Color.Transparent,
            focusedBorderColor = Color.Transparent,
        ),
    )
}
