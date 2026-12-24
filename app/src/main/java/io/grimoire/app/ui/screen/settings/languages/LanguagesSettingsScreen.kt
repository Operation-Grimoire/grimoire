package io.grimoire.app.ui.screen.settings.languages

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.screen.settings.appLanguageName
import io.grimoire.app.ui.screen.settings.asString
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsNavRow
import io.grimoire.app.ui.settings.SettingsValueRow
import io.grimoire.app.util.AppLocale

@Composable
fun LanguagesSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToSourceLanguages: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var pickerOpen by remember { mutableStateOf(false) }
    val currentTag = remember { AppLocale.storedTag(context) }

    SettingsPageScaffold(stringResource(R.string.settings_languages_title), onNavigateBack, modifier) {
        SettingsValueRow(
            SettingEntry.AppLanguage,
            value = appLanguageName(currentTag).asString(),
            onClick = { pickerOpen = true },
        )
        SettingsNavRow(SettingEntry.ContentLanguages, onNavigateToSourceLanguages)
    }

    if (pickerOpen) {
        AppLanguageDialog(
            selectedTag = currentTag,
            onDismiss = { pickerOpen = false },
            onSelect = { tag ->
                pickerOpen = false
                if (tag != currentTag) {
                    // Recreate the activity so every resource re-resolves in the
                    // newly-chosen language. attachBaseContext picks up the new tag.
                    if (AppLocale.setTag(context, tag)) context.findActivity()?.recreate()
                }
            },
        )
    }
}

@Composable
private fun AppLanguageDialog(
    selectedTag: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.language_picker_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                AppLocale.supported.forEach { tag ->
                    Row(
                        selected = tag == selectedTag,
                        label = appLanguageName(tag).asString(),
                        onClick = { onSelect(tag) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun Row(selected: Boolean, label: String, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}

/** Walks the ContextWrapper chain to the hosting Activity so we can recreate it. */
private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
