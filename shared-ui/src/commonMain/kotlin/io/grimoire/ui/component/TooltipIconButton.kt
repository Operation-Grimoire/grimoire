package io.grimoire.ui.component

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Row action button that reveals a short text [label] above the icon while
 * pressed and held: the icon slides down to make room and the button's row
 * weight grows, so it gains space while siblings give way. A quick tap just
 * invokes [onClick]. Must be placed inside a [RowScope] (e.g. an action bar).
 *
 * When the same row toggles which actions apply to the current selection,
 * pass [visible] for the relevant predicate instead of conditionally
 * skipping the call — the button then smoothly shrinks/grows its weight
 * and fades, and siblings reflow to fill the freed space. [enabled] keeps
 * the button visible but dims the icon and ignores taps (the tooltip still
 * appears on long-press, so the action remains discoverable).
 */
@Composable
fun RowScope.TooltipIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    enabled: Boolean = true,
    tint: Color = LocalContentColor.current,
) {
    var pressed by remember { mutableStateOf(false) }
    val currentOnClick by rememberUpdatedState(onClick)
    val currentEnabled by rememberUpdatedState(enabled)
    val haptics = LocalHapticFeedback.current
    // Freeze visibility (and weight) while the bar animates out; reflow normally otherwise.
    val barVisible = LocalActionBarVisible.current
    var lastVisible by remember { mutableStateOf(visible) }
    if (barVisible) lastVisible = visible
    val effectiveVisible = if (barVisible) visible else lastVisible
    // Combine press-grow (1f → 2f) with show/hide (×1f or ×0f). RowScope.weight
    // requires a strictly positive value, so the hidden state floors to a
    // sub-pixel weight that effectively removes the button from the row.
    val weight by animateFloatAsState(
        targetValue = (if (effectiveVisible) 1f else 0f) * (if (pressed) 2f else 1f),
        label = "tooltipWeight",
    )
    val alpha by animateFloatAsState(
        targetValue = when {
            !effectiveVisible -> 0f
            !enabled -> 0.38f
            else -> 1f
        },
        label = "tooltipAlpha",
    )
    val iconShift by animateDpAsState(
        targetValue = if (pressed) 8.dp else 0.dp,
        label = "tooltipIconShift",
    )
    // Hovering or focusing reveals the label too, so mouse and keyboard users can read it without a long press.
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val labelProgress by animateFloatAsState(
        targetValue = if ((pressed || hovered || focused) && effectiveVisible) 1f else 0f,
        label = "tooltipLabelProgress",
    )

    Box(
        modifier = modifier
            .weight(weight.coerceAtLeast(0.0001f))
            .height(56.dp)
            .graphicsLayer { this.alpha = alpha }
            .hoverable(interactionSource)
            .then(
                if (effectiveVisible) {
                    Modifier
                        .onKeyEvent { event ->
                            if (currentEnabled && event.type == KeyEventType.KeyUp &&
                                (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
                            ) {
                                currentOnClick()
                                true
                            } else false
                        }
                        .focusable(enabled = enabled, interactionSource = interactionSource)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            // The label is only drawn while held, hovered or focused.
                            contentDescription = label
                            if (!enabled) disabled()
                            onClick { if (currentEnabled) { currentOnClick(); true } else false }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { if (currentEnabled) currentOnClick() },
                                onLongPress = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    pressed = true
                                },
                                onPress = {
                                    tryAwaitRelease()
                                    pressed = false
                                },
                            )
                        }
                } else Modifier
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
            // Visible overflow so the label is never clipped even if the
            // grown button is still narrower than the text.
            overflow = TextOverflow.Visible,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .graphicsLayer {
                    this.alpha = labelProgress
                    translationY = (1f - labelProgress) * 8.dp.toPx()
                },
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.graphicsLayer { translationY = iconShift.toPx() },
        )
    }
}

/** Row action with its [label] always shown under the icon, for bars of up to four actions. */
@Composable
fun RowScope.LabeledActionButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = LocalContentColor.current,
) {
    Column(
        modifier = modifier
            .weight(1f)
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .padding(horizontal = 2.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 2,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
