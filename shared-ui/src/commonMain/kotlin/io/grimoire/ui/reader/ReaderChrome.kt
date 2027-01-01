package io.grimoire.ui.reader

import io.grimoire.ui.icon.VisibilityOff
import io.grimoire.ui.component.BarLabel
import io.grimoire.ui.component.LabeledActionButton
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import io.grimoire.ui.icon.Close
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.component.LabeledBottomBar
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.ArrowBack
import io.grimoire.ui.icon.NavigateBefore
import io.grimoire.ui.icon.NavigateNext
import io.grimoire.ui.icon.Settings
import io.grimoire.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Reader top bar: back, chapter title, platform actions and a strip with how far the reader
 * is in the chapter and in the novel. A null percentage is left out, and the strip with both.
 * Slides in and out with [visible].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderTopBar(
    visible: Boolean,
    title: String,
    colors: ReaderColors,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    chapterPercent: Int? = null,
    novelPercent: Int? = null,
    /** The app's word for reading that is not saved, while that is on. */
    incognito: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
    ) {
        Column {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.background,
                    titleContentColor = colors.foreground,
                    navigationIconContentColor = colors.foreground,
                    actionIconContentColor = colors.foreground,
                ),
                navigationIcon = {
                    PlainTooltipIconButton(onClick = onBack, tooltip = stringResource(Res.string.action_back)) {
                        Icon(AppIcons.ArrowBack, contentDescription = stringResource(Res.string.action_back))
                    }
                },
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = actions,
            )
            if (incognito != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.background)
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .semantics(mergeDescendants = true) {},
                ) {
                    Icon(AppIcons.VisibilityOff, contentDescription = null, tint = colors.foreground, modifier = Modifier.size(16.dp))
                    Text(incognito, style = MaterialTheme.typography.labelMedium, color = colors.foreground)
                }
            }
            // Thin progress strip directly under the top bar; hides with it.
            if (chapterPercent != null || novelPercent != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.background)
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ProgressLabel(chapterPercent?.let { stringResource(Res.string.reader_chapter_progress, it.coerceIn(0, 100)) }, colors)
                    ProgressLabel(novelPercent?.let { stringResource(Res.string.reader_novel_progress, it.coerceIn(0, 100)) }, colors)
                }
            }
        }
    }
}

@Composable
private fun ProgressLabel(text: String?, colors: ReaderColors) {
    Text(
        // Compose resources keep the Android "%%" escape literally.
        text = text?.replace("%%", "%").orEmpty(),
        style = MaterialTheme.typography.labelSmall,
        color = colors.foreground.copy(alpha = 0.7f),
    )
}

/**
 * Reader bottom bar: previous, platform read-aloud controls, settings and next, each with its name.
 * Slides in and out with [visible]. [barModifier] is for the bar without the system bar under it.
 */
@Composable
fun ReaderBottomBar(
    visible: Boolean,
    colors: ReaderColors,
    hasPrevious: Boolean,
    hasNext: Boolean,
    onPrevious: () -> Unit,
    onSettings: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier,
    settingsModifier: Modifier = Modifier,
    nextModifier: Modifier = Modifier,
    readAloud: @Composable RowScope.() -> Unit = {},
) {
    LabeledBottomBar(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
        containerColor = colors.background,
        contentColor = colors.foreground,
        rowModifier = barModifier,
    ) {
        LabeledActionButton(
            icon = AppIcons.NavigateBefore,
            label = stringResource(Res.string.reader_previous_chapter),
            onClick = onPrevious,
            enabled = hasPrevious,
        )
        readAloud()
        LabeledActionButton(
            icon = AppIcons.Settings,
            label = stringResource(Res.string.reader_settings),
            onClick = onSettings,
            modifier = settingsModifier,
        )
        LabeledActionButton(
            icon = AppIcons.NavigateNext,
            label = stringResource(Res.string.reader_next_chapter),
            onClick = onNext,
            modifier = nextModifier,
            enabled = hasNext,
        )
    }
}

/** Chapter heading at the top of the reader list, styled like the body text. */
@Composable
fun ReaderChapterTitle(title: String, colors: ReaderColors, fontFamily: FontFamily, layout: ReaderTextLayout) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge.copy(
            fontFamily = fontFamily,
            color = colors.foreground,
            textAlign = layout.textAlign,
            textDirection = layout.textDirection,
        ),
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
    )
}

/** A scene break between paragraphs. */
@Composable
fun ReaderSeparator(colors: ReaderColors, paragraphSpacing: Int) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = (paragraphSpacing * 2).dp),
        contentAlignment = Alignment.Center,
    ) {
        HorizontalDivider(modifier = Modifier.fillMaxWidth(0.4f), color = colors.foreground.copy(alpha = 0.4f))
    }
}

/** End of the chapter: the way to the next one, or a note that there is none yet. */
@Composable
fun ReaderChapterEnd(hasNext: Boolean, colors: ReaderColors, onNext: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (hasNext) {
            Button(
                onClick = onNext,
                colors = ButtonDefaults.buttonColors(containerColor = colors.foreground, contentColor = colors.background),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(Res.string.reader_next_chapter)) }
        } else {
            Text(
                stringResource(Res.string.reader_no_more_chapters),
                style = MaterialTheme.typography.bodySmall,
                color = colors.foreground.copy(alpha = 0.8f),
            )
        }
    }
}

/** A text button on the page, in the page's own colours. */
@Composable
fun ReaderTextButton(label: String, colors: ReaderColors, onClick: () -> Unit) {
    TextButton(onClick = onClick, colors = ButtonDefaults.textButtonColors(contentColor = colors.foreground)) { Text(label) }
}

/** A chapter that could not be shown: why, and what the reader can do about it. */
@Composable
fun ReaderError(
    message: String,
    colors: ReaderColors,
    modifier: Modifier = Modifier,
    title: String? = null,
    actions: @Composable () -> Unit,
) {
    Column(modifier.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (title != null) {
            Text(
                title,
                color = colors.foreground,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                message,
                color = colors.foreground.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        } else {
            Text(message, color = colors.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        FlowRow(
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(top = if (title != null) 12.dp else 8.dp),
        ) { actions() }
    }
}

/**
 * A notice over the page, in the page's colours reversed. It stays until it is acted on or
 * dismissed, and never moves the text.
 */
@Composable
fun ReaderNotice(
    message: String,
    colors: ReaderColors,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    maxLines: Int = Int.MAX_VALUE,
) {
    Surface(
        color = colors.foreground,
        contentColor = colors.background,
        shape = MaterialTheme.shapes.small,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        val action: @Composable () -> Unit = {
            if (actionLabel != null) TextButton(
                onClick = onAction,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.background),
            ) { Text(actionLabel) }
        }
        // Side by side, large text would leave the message a word or two per line.
        val below = LocalDensity.current.fontScale > 1.3f
        Column(horizontalAlignment = Alignment.End) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                )
                if (!below) action()
                PlainTooltipIconButton(onClick = onDismiss, tooltip = stringResource(Res.string.action_close)) {
                    Icon(AppIcons.Close, contentDescription = stringResource(Res.string.action_close))
                }
            }
            if (below) action()
        }
    }
}

/** The read-aloud slot of the bottom bar while speech is starting: same size as the button it stands in for. */
@Composable
fun RowScope.ReaderStartingButton(label: String, colors: ReaderColors, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .weight(1f)
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), color = colors.foreground, strokeWidth = 2.dp)
        BarLabel(label, colors.foreground)
    }
}

/** Body text style for the reader's paragraphs. */
fun readerTextStyle(fontSize: Int, lineHeightTimes10: Int, font: ReaderFont, colors: ReaderColors, layout: ReaderTextLayout): TextStyle =
    TextStyle(
        fontSize = androidx.compose.ui.unit.TextUnit(fontSize.toFloat(), androidx.compose.ui.unit.TextUnitType.Sp),
        lineHeight = androidx.compose.ui.unit.TextUnit(fontSize * lineHeightTimes10 / 10f, androidx.compose.ui.unit.TextUnitType.Sp),
        fontFamily = font.fontFamily,
        color = colors.foreground,
        textAlign = layout.textAlign,
        textDirection = layout.textDirection,
    )
