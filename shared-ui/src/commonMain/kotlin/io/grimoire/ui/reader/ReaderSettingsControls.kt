package io.grimoire.ui.reader

import io.grimoire.ui.icon.*
import io.grimoire.ui.resources.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.grimoire.ui.component.sheet.StepperRow
import org.jetbrains.compose.resources.stringResource

/** One choice in a row of reader options. Every picker here uses it, so a selection looks the same in all. */
@Composable
private fun RowScope.OptionTile(
    selected: Boolean,
    onClick: () -> Unit,
    weight: Float = 1f,
    background: Color = Color.Transparent,
    content: @Composable () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = Modifier
            .weight(weight)
            .height(56.dp)
            .clip(shape)
            .background(background)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = shape,
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun OptionRow(modifier: Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier = modifier.selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    content = content,
)

@Composable
fun ReaderColorThemePicker(
    selected: ReaderColorTheme,
    onSelect: (ReaderColorTheme) -> Unit,
    modifier: Modifier = Modifier,
) {
    OptionRow(modifier) {
        ReaderColorTheme.entries.forEach { theme ->
            val colors = theme.readerColors
            OptionTile(theme == selected, { onSelect(theme) }, background = colors.background) {
                Text(
                    text = stringResource(
                        when (theme) {
                            ReaderColorTheme.LIGHT -> Res.string.reader_theme_light
                            ReaderColorTheme.SEPIA -> Res.string.reader_theme_sepia
                            ReaderColorTheme.DARK -> Res.string.reader_theme_dark
                            ReaderColorTheme.BLACK -> Res.string.reader_theme_black
                        },
                    ),
                    color = colors.foreground,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
fun FontPicker(
    selected: ReaderFont,
    onSelect: (ReaderFont) -> Unit,
    modifier: Modifier = Modifier,
) {
    OptionRow(modifier) {
        ReaderFont.entries.forEach { font ->
            OptionTile(font == selected, { onSelect(font) }) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Aa", fontFamily = font.fontFamily, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = font.localizedDisplayName(),
                        fontFamily = font.fontFamily,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
fun ReaderFont.localizedDisplayName(): String = stringResource(
    when (this) {
        ReaderFont.DEFAULT -> Res.string.reader_font_sans
        ReaderFont.SERIF -> Res.string.reader_font_serif
        ReaderFont.MONOSPACE -> Res.string.reader_font_mono
    },
)

@Composable
internal fun TextAlignPicker(
    selected: ReaderTextAlign,
    onSelect: (ReaderTextAlign) -> Unit,
    modifier: Modifier = Modifier,
) {
    OptionRow(modifier) {
        ReaderTextAlign.entries.forEach { align ->
            val icon = align.icon
            // The one choice an icon cannot show gets the room its word needs.
            OptionTile(align == selected, { onSelect(align) }, weight = if (icon == null) 1.6f else 1f) {
                val label = stringResource(
                    when (align) {
                        ReaderTextAlign.AUTO -> Res.string.reader_align_auto
                        ReaderTextAlign.LEFT -> Res.string.reader_align_left
                        ReaderTextAlign.RIGHT -> Res.string.reader_align_right
                        ReaderTextAlign.CENTER -> Res.string.reader_align_center
                        ReaderTextAlign.JUSTIFY -> Res.string.reader_align_justify
                    },
                )
                if (icon == null) Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                else Icon(icon, contentDescription = label)
            }
        }
    }
}

private val ReaderTextAlign.icon: ImageVector?
    get() = when (this) {
        ReaderTextAlign.AUTO -> null
        ReaderTextAlign.LEFT -> AppIcons.FormatAlignLeft
        ReaderTextAlign.RIGHT -> AppIcons.FormatAlignRight
        ReaderTextAlign.CENTER -> AppIcons.FormatAlignCenter
        ReaderTextAlign.JUSTIFY -> AppIcons.FormatAlignJustify
    }

/**
 * Size and spacing of the chapter text, for the reader's sheet and the settings page alike.
 * [rowPadding] is inside the modifier of each row, so a row can be marked over the full width.
 */
@Composable
fun ReaderTextSteppers(
    fontSize: Int,
    lineHeightTimes10: Int,
    paragraphSpacing: Int,
    onFontSize: (Int) -> Unit,
    onLineHeight: (Int) -> Unit,
    onParagraphSpacing: (Int) -> Unit,
    modifier: Modifier = Modifier,
    rowPadding: PaddingValues = PaddingValues(0.dp),
    fontSizeModifier: Modifier = Modifier,
    lineHeightModifier: Modifier = Modifier,
    paragraphSpacingModifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        StepperRow(
            label = stringResource(Res.string.reader_font_size),
            value = "$fontSize",
            onDecrement = { onFontSize(fontSize - 1) },
            onIncrement = { onFontSize(fontSize + 1) },
            decrementEnabled = fontSize > 12,
            incrementEnabled = fontSize < 32,
            modifier = fontSizeModifier.padding(rowPadding),
        )
        StepperRow(
            label = stringResource(Res.string.reader_line_height),
            value = "${lineHeightTimes10 / 10}.${lineHeightTimes10 % 10}×",
            onDecrement = { onLineHeight(lineHeightTimes10 - 1) },
            onIncrement = { onLineHeight(lineHeightTimes10 + 1) },
            decrementEnabled = lineHeightTimes10 > 10,
            incrementEnabled = lineHeightTimes10 < 30,
            modifier = lineHeightModifier.padding(rowPadding),
        )
        StepperRow(
            label = stringResource(Res.string.reader_paragraph_spacing),
            value = "$paragraphSpacing",
            onDecrement = { onParagraphSpacing(paragraphSpacing - 4) },
            onIncrement = { onParagraphSpacing(paragraphSpacing + 4) },
            decrementEnabled = paragraphSpacing > 0,
            incrementEnabled = paragraphSpacing < 32,
            modifier = paragraphSpacingModifier.padding(rowPadding),
        )
    }
}
