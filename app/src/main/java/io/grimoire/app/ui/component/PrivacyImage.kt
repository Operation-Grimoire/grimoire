package io.grimoire.app.ui.component

import io.grimoire.ui.component.*
import io.grimoire.app.R
import io.grimoire.ui.icon.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private const val TAP_TOGGLE_THRESHOLD_MS = 200L

/**
 * Hidden behind a placeholder until pressed. A short tap toggles [revealed] through [onTapToggle],
 * holding shows the image only while held. Nothing is requested before the first touch.
 */
@Composable
fun PrivacyImage(
    model: String,
    contentDescription: String?,
    revealed: Boolean,
    onTapToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var triggered by remember(model) { mutableStateOf(revealed) }
    var pressed by remember(model) { mutableStateOf(false) }
    val image = rememberInlineImageState(model)

    LaunchedEffect(revealed) {
        if (revealed) triggered = true
    }

    val target = if (revealed || pressed) 1f else 0f
    val alpha by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(IMAGE_FADE_MS),
        label = "privacyImageAlpha",
    )

    val toggleLabel = stringResource(if (revealed) R.string.privacy_image_hide else R.string.privacy_image_reveal)
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
        InlineImageFrame(
            state = image,
            modifier = modifier
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .pointerInput(model) {
                    detectTapGestures(
                        onPress = {
                            triggered = true
                            pressed = true
                            val startMs = System.currentTimeMillis()
                            val released = tryAwaitRelease()
                            pressed = false
                            if (released && System.currentTimeMillis() - startMs < TAP_TOGGLE_THRESHOLD_MS) {
                                onTapToggle()
                            }
                        },
                    )
                }
                .semantics {
                    role = Role.Button
                    onClick(toggleLabel) { onTapToggle(); true }
                },
        ) {
            if (triggered) {
                InlineImage(model, contentDescription, image, Modifier.alpha(alpha))
            }

            if (!image.failed) Column(
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(1f - alpha),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = AppIcons.HideImage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.privacy_image_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
