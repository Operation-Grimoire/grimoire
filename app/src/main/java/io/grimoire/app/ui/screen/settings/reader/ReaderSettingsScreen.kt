package io.grimoire.app.ui.screen.settings.reader

import androidx.compose.foundation.isSystemInDarkTheme
import io.grimoire.app.data.preferences.resolveReaderColorTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.grimoire.app.data.preferences.MarkAsReadStrategy
import io.grimoire.ui.reader.ReaderColorThemePicker
import io.grimoire.ui.reader.FontPicker
import io.grimoire.ui.reader.MARK_AS_READ_PARAGRAPHS
import io.grimoire.ui.reader.ReaderTextSteppers
import androidx.hilt.navigation.compose.hiltViewModel
import io.grimoire.app.data.preferences.ReaderOrientation
import io.grimoire.ui.component.sheet.SingleChoiceSegmented
import io.grimoire.ui.component.sheet.StepperRow
import io.grimoire.app.ui.screen.settings.SettingsViewModel
import io.grimoire.app.ui.screen.settings.common.SettingsControlRow
import io.grimoire.app.ui.screen.settings.common.SettingsPageScaffold
import io.grimoire.app.ui.screen.settings.common.SettingsSectionHeader
import io.grimoire.app.ui.settings.SettingEntry
import io.grimoire.app.ui.settings.SettingsSwitchRow
import io.grimoire.app.ui.settings.settingAnchor
import io.grimoire.app.R

@Composable
fun ReaderSettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
    pageViewModel: ReaderSettingsViewModel = hiltViewModel(),
) {
    val showChapterProgress by pageViewModel.showChapterProgress.collectAsState()
    val showNovelProgress by pageViewModel.showNovelProgress.collectAsState()
    val animateGrimoire by pageViewModel.animateGrimoire.collectAsState()
    val markAsReadStrategy by viewModel.readerMarkAsReadStrategy.collectAsState()
    val threshold by viewModel.readerMarkAsReadThreshold.collectAsState()
    val savedParagraphsFromEnd by viewModel.readerMarkAsReadParagraphsFromEnd.collectAsState()
    val paragraphsFromEnd = savedParagraphsFromEnd.coerceIn(MARK_AS_READ_PARAGRAPHS)
    val orientation by viewModel.readerOrientation.collectAsState()
    val hideNotificationBar by viewModel.readerHideNotificationBar.collectAsState()
    val hideInlineImages by viewModel.readerHideInlineImages.collectAsState()
    val savedColorTheme by viewModel.readerColorTheme.collectAsState()
    val colorTheme = resolveReaderColorTheme(savedColorTheme, isSystemInDarkTheme())
    val font by viewModel.readerFont.collectAsState()
    val fontSize by viewModel.readerFontSize.collectAsState()
    val lineHeightTimes10 by viewModel.readerLineHeightTimes10.collectAsState()
    val paragraphSpacing by viewModel.readerParagraphSpacing.collectAsState()

    SettingsPageScaffold(stringResource(R.string.settings_reader_title), onNavigateBack, modifier) {
        SettingsSectionHeader(stringResource(R.string.settings_section_appearance))
        SettingsControlRow(SettingEntry.ReaderColorTheme) {
            ReaderColorThemePicker(selected = colorTheme, onSelect = viewModel::setReaderColorTheme)
        }
        SettingsControlRow(SettingEntry.ReaderFont) {
            FontPicker(selected = font, onSelect = viewModel::setReaderFont)
        }
        ReaderTextSteppers(
            fontSize = fontSize,
            lineHeightTimes10 = lineHeightTimes10,
            paragraphSpacing = paragraphSpacing,
            onFontSize = viewModel::setReaderFontSize,
            onLineHeight = viewModel::setReaderLineHeight,
            onParagraphSpacing = viewModel::setReaderParagraphSpacing,
            rowPadding = PaddingValues(start = 16.dp, end = 4.dp),
            fontSizeModifier = Modifier.settingAnchor(SettingEntry.FontSize),
            lineHeightModifier = Modifier.settingAnchor(SettingEntry.LineHeight),
            paragraphSpacingModifier = Modifier.settingAnchor(SettingEntry.ParagraphSpacing),
        )

        SettingsSectionHeader(stringResource(R.string.settings_section_reading))
        SettingsControlRow(SettingEntry.AutoMarkRead) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SingleChoiceSegmented(
                    options = MarkAsReadStrategy.entries,
                    selected = markAsReadStrategy,
                    onSelect = viewModel::setReaderMarkAsReadStrategy,
                    label = { value ->
                        when (value) {
                            MarkAsReadStrategy.PERCENT -> stringResource(R.string.reader_mark_percent)
                            MarkAsReadStrategy.PARAGRAPHS_FROM_END -> stringResource(R.string.reader_mark_near_end)
                            MarkAsReadStrategy.AT_END -> stringResource(R.string.reader_mark_at_end)
                        }
                    },
                    contentPadding = PaddingValues(0.dp),
                )
                when (markAsReadStrategy) {
                    MarkAsReadStrategy.PERCENT -> StepperRow(
                        label = stringResource(R.string.reader_mark_at),
                        value = "$threshold%",
                        onDecrement = { viewModel.setReaderMarkAsReadThreshold(threshold - 5) },
                        onIncrement = { viewModel.setReaderMarkAsReadThreshold(threshold + 5) },
                        decrementEnabled = threshold > 50,
                        incrementEnabled = threshold < 100,
                    )
                    MarkAsReadStrategy.PARAGRAPHS_FROM_END -> StepperRow(
                        label = stringResource(R.string.reader_settings_within_last),
                        value = pluralStringResource(
                            R.plurals.reader_settings_paragraph_count,
                            paragraphsFromEnd,
                            paragraphsFromEnd,
                        ),
                        onDecrement = { viewModel.setReaderMarkAsReadParagraphsFromEnd(paragraphsFromEnd - 1) },
                        onIncrement = { viewModel.setReaderMarkAsReadParagraphsFromEnd(paragraphsFromEnd + 1) },
                        decrementEnabled = paragraphsFromEnd > MARK_AS_READ_PARAGRAPHS.first,
                        incrementEnabled = paragraphsFromEnd < MARK_AS_READ_PARAGRAPHS.last,
                    )
                    MarkAsReadStrategy.AT_END -> Unit
                }
            }
        }

        SettingsSectionHeader(stringResource(R.string.settings_section_display))
        SettingsControlRow(SettingEntry.ScreenRotation) {
            SingleChoiceSegmented(
                options = ReaderOrientation.entries,
                selected = orientation,
                onSelect = viewModel::setReaderOrientation,
                label = { value ->
                    when (value) {
                        ReaderOrientation.FREE -> stringResource(R.string.reader_orientation_auto)
                        ReaderOrientation.PORTRAIT -> stringResource(R.string.reader_orientation_portrait)
                        ReaderOrientation.LANDSCAPE -> stringResource(R.string.reader_orientation_landscape)
                    }
                },
                contentPadding = PaddingValues(0.dp),
            )
        }
        SettingsSwitchRow(SettingEntry.HideStatusBar, hideNotificationBar, { viewModel.setReaderHideNotificationBar(it) })
        SettingsSwitchRow(SettingEntry.ChapterProgress, showChapterProgress, pageViewModel::setShowChapterProgress)
        SettingsSwitchRow(SettingEntry.NovelProgress, showNovelProgress, pageViewModel::setShowNovelProgress)
        SettingsSwitchRow(SettingEntry.AnimateGrimoire, animateGrimoire, pageViewModel::setAnimateGrimoire)

        SettingsSectionHeader(stringResource(R.string.settings_section_privacy))
        SettingsSwitchRow(
            SettingEntry.HideImages,
            subtitle = stringResource(R.string.reader_settings_hide_images_summary),
            checked = hideInlineImages,
            onCheckedChange = { viewModel.setReaderHideInlineImages(it) },
        )
    }
}
