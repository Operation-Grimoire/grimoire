package io.grimoire.ui.reader

import io.grimoire.ui.resources.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.ui.component.SwipeTabRow
import io.grimoire.ui.component.SwipeTabStyle
import io.grimoire.ui.component.sheet.SheetSectionLabel
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

/**
 * What a reader changes while reading: how the page looks, and read aloud in [ttsTab].
 * Everything else about the reader is on its settings page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderSettingsSheet(
    sheetState: SheetState,
    colors: ReaderColors,
    textStyle: TextStyle,
    /** Text of the open chapter. Null hides the preview. */
    previewText: String?,
    fontSize: Int,
    lineHeightTimes10: Int,
    paragraphSpacing: Int,
    readerFont: ReaderFont,
    colorTheme: ReaderColorTheme,
    textAlign: ReaderTextAlign,
    onDismiss: () -> Unit,
    onFontSize: (Int) -> Unit,
    onLineHeight: (Int) -> Unit,
    onParagraphSpacing: (Int) -> Unit,
    onFont: (ReaderFont) -> Unit,
    onColorTheme: (ReaderColorTheme) -> Unit,
    onTextAlign: (ReaderTextAlign) -> Unit,
    ttsTab: @Composable () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        scrimColor = Color.Transparent,
    ) {
        SwipeTabRow(
            tabs = listOf(
                stringResource(Res.string.reader_display_tab),
                stringResource(Res.string.reader_tts_tab),
            ),
            style = SwipeTabStyle.Secondary,
            // Inside a sheet: wrap the page height instead of filling the screen.
            fillHeight = false,
        ) { page ->
            if (page == 0) ReaderDisplaySettings(
                colors = colors,
                textStyle = textStyle,
                previewText = previewText,
                fontSize = fontSize,
                lineHeightTimes10 = lineHeightTimes10,
                paragraphSpacing = paragraphSpacing,
                readerFont = readerFont,
                colorTheme = colorTheme,
                textAlign = textAlign,
                onFontSize = onFontSize,
                onLineHeight = onLineHeight,
                onParagraphSpacing = onParagraphSpacing,
                onFont = onFont,
                onColorTheme = onColorTheme,
                onTextAlign = onTextAlign,
            ) else ttsTab()
        }
    }
}

@Composable
private fun ReaderDisplaySettings(
    colors: ReaderColors,
    textStyle: TextStyle,
    previewText: String?,
    fontSize: Int,
    lineHeightTimes10: Int,
    paragraphSpacing: Int,
    readerFont: ReaderFont,
    colorTheme: ReaderColorTheme,
    textAlign: ReaderTextAlign,
    onFontSize: (Int) -> Unit,
    onLineHeight: (Int) -> Unit,
    onParagraphSpacing: (Int) -> Unit,
    onFont: (ReaderFont) -> Unit,
    onColorTheme: (ReaderColorTheme) -> Unit,
    onTextAlign: (ReaderTextAlign) -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // Keep the preview above the scrolling options when there is room, so a change stays visible.
        val pinPreview = !constraints.hasBoundedHeight || maxHeight >= 420.dp
        val previewMaxHeight = if (constraints.hasBoundedHeight) {
            (maxHeight * 0.30f).coerceAtMost(156.dp)
        } else {
            156.dp
        }
        val preview: @Composable () -> Unit = {
            if (previewText != null) {
                ReaderPreviewCard(colors, textStyle, previewText, Modifier.heightIn(max = previewMaxHeight))
            }
        }
        val pickerModifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        Column(modifier = Modifier.fillMaxWidth()) {
            if (pinPreview) preview()
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(top = 4.dp, bottom = 16.dp),
            ) {
                if (!pinPreview) preview()

                SheetSectionLabel(stringResource(Res.string.reader_color_theme))
                Spacer(Modifier.height(6.dp))
                ReaderColorThemePicker(colorTheme, onColorTheme, pickerModifier)

                SheetSectionLabel(stringResource(Res.string.reader_font))
                Spacer(Modifier.height(6.dp))
                FontPicker(readerFont, onFont, pickerModifier)

                Spacer(Modifier.height(8.dp))
                ReaderTextSteppers(
                    fontSize = fontSize,
                    lineHeightTimes10 = lineHeightTimes10,
                    paragraphSpacing = paragraphSpacing,
                    onFontSize = onFontSize,
                    onLineHeight = onLineHeight,
                    onParagraphSpacing = onParagraphSpacing,
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp),
                )

                SheetSectionLabel(stringResource(Res.string.reader_text_alignment))
                Spacer(Modifier.height(6.dp))
                TextAlignPicker(textAlign, onTextAlign, pickerModifier)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderPreviewCard(
    colors: ReaderColors,
    textStyle: TextStyle,
    previewText: String,
    modifier: Modifier = Modifier,
) {
    // The page colour outlines the card by itself, unless the sheet is almost the same colour.
    val blends = abs(colors.background.luminance() - BottomSheetDefaults.ContainerColor.luminance()) < 0.1f
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.background,
        border = if (blends) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = previewText,
            style = textStyle,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}
