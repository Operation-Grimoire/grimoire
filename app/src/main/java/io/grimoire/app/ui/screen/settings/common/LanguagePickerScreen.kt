package io.grimoire.app.ui.screen.settings.common

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import io.grimoire.ui.icon.*
import io.grimoire.ui.component.PlainTooltipIconButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.api.model.lang.Language
import io.grimoire.app.R

/**
 * State holder for the optional "Override global" toggle shown at the top of
 * the per-source picker. Pass `null` from the global picker.
 */
data class OverrideToggle(
    val enabled: Boolean,
    val onToggle: (Boolean) -> Unit,
)

/** How a language in the per-source picker differs from the global selection. */
internal enum class LanguageDiff {
    /** The same as the global selection, or there is nothing to compare with. */
    NONE,

    /** Checked here but not in the global selection. */
    ADDED_HERE,

    /** In the global selection but unchecked here. */
    HIDDEN_HERE,
}

internal fun languageDiff(checkedHere: Boolean, inGlobal: Boolean): LanguageDiff = when {
    checkedHere && !inGlobal -> LanguageDiff.ADDED_HERE
    !checkedHere && inGlobal -> LanguageDiff.HIDDEN_HERE
    else -> LanguageDiff.NONE
}

/**
 * The single picker UI shared by the global content-language picker and the
 * per-source override picker. Extensions never render their own picker — they
 * just declare `availableLanguages()` (data) and the host shows this.
 *
 * @param available languages to render as rows (already in the order to show).
 * @param enabled current selection, or null while it is being read.
 * @param onToggle invoked with the language when a row is tapped. The caller saves it at once.
 * @param overrideToggle if non-null, an extra toggle is shown above the list.
 *   When the toggle is off, the list rows are disabled.
 * @param globalSet the global selection — only used to compute the per-source
 *   diff badges. Pass `null` from the global picker.
 * @param helper top-of-screen helper text.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanguagePickerScreen(
    title: String,
    available: List<Language>,
    enabled: Set<Language>?,
    onToggle: (Language) -> Unit,
    onNavigateBack: () -> Unit,
    overrideToggle: OverrideToggle? = null,
    globalSet: Set<Language>? = null,
    helper: String? = null,
    modifier: Modifier = Modifier,
) {
    val showDiff = globalSet != null && (overrideToggle?.enabled ?: true)
    val rowsEnabled = overrideToggle?.enabled ?: true

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onNavigateBack, tooltip = stringResource(R.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(title) },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (enabled == null) return@Column

            if (helper != null) {
                Text(
                    helper,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            if (overrideToggle != null) {
                SettingsSwitchRow(
                    title = stringResource(R.string.language_override_global),
                    subtitle = if (overrideToggle.enabled) {
                        null
                    } else {
                        stringResource(R.string.language_override_off_helper)
                    },
                    checked = overrideToggle.enabled,
                    onCheckedChange = overrideToggle.onToggle,
                )
                HorizontalDivider()
            }

            LazyColumn(Modifier.fillMaxSize()) {
                items(available, key = { it.code }) { lang ->
                    val checkedHere = lang in enabled
                    LanguageRow(
                        language = lang,
                        checked = checkedHere,
                        enabled = rowsEnabled,
                        diff = if (showDiff) {
                            languageDiff(checkedHere, inGlobal = lang in globalSet.orEmpty())
                        } else {
                            LanguageDiff.NONE
                        },
                        onToggle = { onToggle(lang) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LanguageRow(
    language: Language,
    checked: Boolean,
    enabled: Boolean,
    diff: LanguageDiff,
    onToggle: () -> Unit,
) {
    val diffLabel = when (diff) {
        LanguageDiff.NONE -> null
        LanguageDiff.ADDED_HERE -> stringResource(R.string.language_added_here)
        LanguageDiff.HIDDEN_HERE -> stringResource(R.string.language_hidden_here)
    }
    ListItem(
        headlineContent = {
            Text(
                language.displayName,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        },
        supportingContent = language.nativeName
            .takeIf { it != language.displayName }
            ?.let { native -> { Text(native) } },
        leadingContent = {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        },
        trailingContent = diffLabel?.let { { Text(it) } },
        modifier = Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Checkbox,
            onValueChange = { onToggle() },
        ),
    )
}
