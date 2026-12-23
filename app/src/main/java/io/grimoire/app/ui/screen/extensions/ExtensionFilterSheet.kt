package io.grimoire.app.ui.screen.extensions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.screen.browse.CheckOptionRow
import io.grimoire.app.ui.screen.browse.ChoiceDropdown
import io.grimoire.app.ui.screen.browse.SearchableOptionList
import io.grimoire.app.util.languageLabel
import io.grimoire.ui.component.sheet.MultiSelectSummaryRow
import io.grimoire.ui.component.sheet.SheetSectionLabel
import io.grimoire.ui.component.sheet.SingleChoiceSegmented

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionFilterSheet(
    section: ExtensionSection,
    onSection: (ExtensionSection) -> Unit,
    updateCount: Int,
    languages: List<String>,
    selectedLanguages: Set<String>,
    onToggleLanguage: (String) -> Unit,
    onClearLanguages: () -> Unit,
    adultFilter: AdultFilter,
    onAdultFilter: (AdultFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    var pickingLanguages by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        // The picker replaces the form inside the same sheet instead of opening over it.
        BackHandler(enabled = pickingLanguages) { pickingLanguages = false }
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            if (pickingLanguages) {
                SheetPageHeader(
                    title = stringResource(R.string.extensions_language),
                    onBack = { pickingLanguages = false },
                    action = {
                        TextButton(onClick = onClearLanguages, enabled = selectedLanguages.isNotEmpty()) {
                            Text(stringResource(R.string.action_clear))
                        }
                    },
                )
                SearchableOptionList(
                    options = languages,
                    optionLabel = ::languageLabel,
                    optionKey = { it },
                ) { code ->
                    CheckOptionRow(
                        name = languageLabel(code),
                        checked = code in selectedLanguages,
                        onToggle = { onToggleLanguage(code) },
                    )
                }
            } else {
                SheetPageHeader(stringResource(R.string.extensions_filters))
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ChoiceDropdown(
                        options = ExtensionSection.entries,
                        selected = section,
                        onSelect = onSection,
                        fieldLabel = stringResource(R.string.extensions_show),
                        label = { value ->
                            when (value) {
                                ExtensionSection.ALL -> stringResource(R.string.extensions_all)
                                ExtensionSection.INSTALLED -> stringResource(R.string.extensions_installed)
                                ExtensionSection.AVAILABLE -> stringResource(R.string.extensions_available)
                                ExtensionSection.UPDATES ->
                                    if (updateCount > 0) stringResource(R.string.extensions_updates_count, updateCount)
                                    else stringResource(R.string.extensions_updates)
                            }
                        },
                    )
                    if (languages.size > 1) {
                        MultiSelectSummaryRow(
                            title = stringResource(R.string.extensions_language),
                            selectedCount = selectedLanguages.size,
                            onClick = { pickingLanguages = true },
                        )
                    }
                    SheetSectionLabel(stringResource(R.string.extensions_adult_content))
                    SingleChoiceSegmented(
                        options = AdultFilter.entries,
                        selected = adultFilter,
                        onSelect = onAdultFilter,
                        label = { value ->
                            when (value) {
                                AdultFilter.ALL -> stringResource(R.string.filter_all)
                                AdultFilter.HIDE -> stringResource(R.string.extensions_hide_adult)
                                AdultFilter.ONLY -> stringResource(R.string.extensions_only_adult)
                            }
                        },
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
        }
    }
}
