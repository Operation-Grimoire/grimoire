package io.grimoire.ui.novel

import io.grimoire.ui.resources.*
import io.grimoire.ui.icon.*
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource

private val ActionRowGap = 4.dp
private val ActionButtonHorizontalPadding = 2.dp

private data class NovelActionItem(
    val icon: ImageVector,
    val label: String,
    val active: Boolean,
    val onClick: () -> Unit,
    val weight: Float = 1f,
    val alpha: Float = 1f,
    val extraModifier: Modifier = Modifier,
)

private data class ActionLabelState(
    val text: String,
    val singleLine: Boolean,
)

/**
 * Prominent action row shown directly below [NovelHeader] (#bookmark-surfacing).
 * Replaces the easy-to-miss top-bar bookmark icon with labeled, Mihon-style actions
 * (icon over caption) spread evenly edge-to-edge so the row reads as intentional
 * rather than a sparse centered cluster. The WebView and category actions live here
 * too, leaving the top bar with just back / title / overflow.
 *
 * Order is category → library → WebView → rate. The category and rate buttons are present only
 * while the novel is in the library; their slots grow/shrink on a shared weight animation so
 * toggling the library reflows the row smoothly instead of snapping, and the library button
 * cross-fades its icon/label/tint between the add and in-library states.
 *
 * Every visible action shares one label text size: long multi-word labels wrap at spaces onto
 * two lines, a single long word steps the row down slightly before falling back to a single-line
 * ellipsis, and at large text scales (such as 200%) the row wraps cleanly into equal columns.
 */
@Composable
fun NovelActionRow(
    inLibrary: Boolean,
    onToggleLibrary: () -> Unit,
    showWebView: Boolean,
    onOpenWebView: () -> Unit,
    categoryName: String?,
    onEditCategory: () -> Unit,
    userRating: Int?,
    onRate: () -> Unit,
    modifier: Modifier = Modifier,
    /** Lets Android attach its guided-tour anchor. */
    addToLibraryModifier: Modifier = Modifier,
    /** Category and rating buttons; a platform without them passes false. */
    showCategory: Boolean = true,
    showRating: Boolean = true,
) {
    // Retain the last name so the category button can animate out without its label
    // blanking mid-collapse (the screen passes null once the novel leaves the library).
    var lastCategoryName by remember { mutableStateOf(categoryName) }
    if (categoryName != null) lastCategoryName = categoryName

    // Drives both the slot width (weight) and a fade for the library-only buttons
    // (category + rate), so they grow in from their edge and shrink back out rather
    // than popping in/out.
    val inLibraryWeight by animateFloatAsState(
        targetValue = if (inLibrary) 1f else 0f,
        label = "inLibraryWeight",
    )

    val libraryLabel = stringResource(
        if (inLibrary) Res.string.novel_action_in_library
        else Res.string.novel_action_add_to_library,
    )
    val webViewLabel = if (showWebView) stringResource(Res.string.novel_action_webview) else null
    val ratingLabel = if (showRating && inLibraryWeight > 0.001f) {
        if (userRating != null) {
            stringResource(Res.string.novel_action_rated, userRating)
        } else {
            stringResource(Res.string.novel_action_rate)
        }
    } else {
        null
    }

    val actions = buildList {
        if (showCategory && inLibraryWeight > 0.001f) {
            add(
                NovelActionItem(
                    icon = AppIcons.Label,
                    label = lastCategoryName ?: "—",
                    active = false,
                    onClick = onEditCategory,
                    weight = inLibraryWeight,
                    alpha = inLibraryWeight.coerceIn(0f, 1f),
                ),
            )
        }
        add(
            NovelActionItem(
                icon = if (inLibrary) AppIcons.Bookmark else AppIcons.BookmarkBorder,
                label = libraryLabel,
                active = inLibrary,
                onClick = onToggleLibrary,
                extraModifier = addToLibraryModifier,
            ),
        )
        if (webViewLabel != null) {
            add(
                NovelActionItem(
                    icon = AppIcons.Language,
                    label = webViewLabel,
                    active = false,
                    onClick = onOpenWebView,
                ),
            )
        }
        if (ratingLabel != null) {
            add(
                NovelActionItem(
                    icon = AppIcons.Star,
                    label = ratingLabel,
                    active = userRating != null,
                    onClick = onRate,
                    weight = inLibraryWeight,
                    alpha = inLibraryWeight.coerceIn(0f, 1f),
                ),
            )
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        val density = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val measurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.labelMedium.copy(textAlign = TextAlign.Center)
        val availableWidthPx = constraints.maxWidth
        val gapPx = with(density) { ActionRowGap.roundToPx() }
        val buttonHorizontalPaddingPx = with(density) { ActionButtonHorizontalPadding.roundToPx() }
        val baseFontSizePx = with(density) { baseStyle.fontSize.toPx() }
        val visibleLabels = actions.map { it.label }

        val plan = remember(
            visibleLabels,
            availableWidthPx,
            gapPx,
            buttonHorizontalPaddingPx,
            baseStyle,
            density,
            layoutDirection,
            measurer,
        ) {
            planNovelActionRow(
                labels = visibleLabels,
                availableWidthPx = availableWidthPx,
                gapPx = gapPx,
                buttonHorizontalPaddingPx = buttonHorizontalPaddingPx,
                baseFontSizePx = baseFontSizePx,
            ) { label, scale, maxWidthPx ->
                val layout = measurer.measure(
                    text = label,
                    style = baseStyle.scaledBy(scale),
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                    constraints = Constraints(maxWidth = maxWidthPx),
                )
                NovelActionLabelMeasurement(
                    minIntrinsicWidthPx = layout.multiParagraph.intrinsics.minIntrinsicWidth,
                    hasVisualOverflow = layout.hasVisualOverflow,
                    breaksInsideWord = layout.lineCount > 1 &&
                        isMidWordBreak(label, layout.getLineEnd(0, visibleEnd = true)),
                )
            }
        }
        val labelStyle = remember(baseStyle, plan.scale) { baseStyle.scaledBy(plan.scale) }

        if (plan.columns >= actions.size) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ActionRowGap),
                // At the top, so the icons stay on one line when a label needs two.
                verticalAlignment = Alignment.Top,
            ) {
                actions.forEachIndexed { index, action ->
                    NovelActionButton(
                        modifier = Modifier.weight(action.weight).then(action.extraModifier),
                        icon = action.icon,
                        label = action.label,
                        textStyle = labelStyle,
                        singleLine = plan.singleLineLabels[index],
                        active = action.active,
                        onClick = action.onClick,
                        contentAlpha = action.alpha,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(ActionRowGap),
            ) {
                actions.indices.chunked(plan.columns).forEach { rowIndices ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ActionRowGap),
                        verticalAlignment = Alignment.Top,
                    ) {
                        rowIndices.forEach { index ->
                            val action = actions[index]
                            NovelActionButton(
                                modifier = Modifier.weight(1f).then(action.extraModifier),
                                icon = action.icon,
                                label = action.label,
                                textStyle = labelStyle,
                                singleLine = plan.singleLineLabels[index],
                                active = action.active,
                                onClick = action.onClick,
                                contentAlpha = action.alpha,
                            )
                        }
                        repeat(plan.columns - rowIndices.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NovelActionButton(
    icon: ImageVector,
    label: String,
    textStyle: TextStyle,
    singleLine: Boolean,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentAlpha: Float = 1f,
) {
    val tint by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "actionTint",
    )
    Column(
        modifier = modifier
            .graphicsLayer { alpha = contentAlpha }
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = ActionButtonHorizontalPadding, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Crossfade(targetState = icon, label = "actionIcon") { current ->
            Icon(
                imageVector = current,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        Crossfade(
            targetState = ActionLabelState(label, singleLine),
            modifier = Modifier.fillMaxWidth(),
            label = "actionLabel",
        ) { current ->
            Text(
                text = current.text,
                style = textStyle,
                color = tint,
                maxLines = if (current.singleLine) 1 else 2,
                softWrap = !current.singleLine,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun TextStyle.scaledBy(scale: Float): TextStyle =
    if (scale == 1f) {
        this
    } else {
        copy(
            fontSize = if (fontSize.isSp) fontSize * scale else fontSize,
            lineHeight = if (lineHeight.isSp) lineHeight * scale else lineHeight,
            letterSpacing = if (letterSpacing.isSp) letterSpacing * scale else letterSpacing,
        )
    }
