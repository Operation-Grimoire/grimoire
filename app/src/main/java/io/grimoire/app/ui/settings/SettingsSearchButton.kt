package io.grimoire.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.ui.component.FloatingToolbar
import io.grimoire.ui.icon.AppIcons
import io.grimoire.ui.icon.Search

/**
 * Opens the search for settings. Floats at the bottom centre of More and Settings, within reach
 * of the thumb and with the look of [FloatingToolbar]. Put it in the page's `Box` with
 * `Modifier.align(Alignment.BottomCenter)`, and end the list with [settingsSearchButtonSpace].
 */
@Composable
internal fun SettingsSearchButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.padding(BUTTON_MARGIN).semantics { role = Role.Button },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing),
            modifier = Modifier.height(buttonHeight()).padding(start = 20.dp, end = 24.dp),
        ) {
            Icon(AppIcons.Search, contentDescription = null)
            Text(stringResource(R.string.settings_search), style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/** The bottom padding that keeps the last row clear of [SettingsSearchButton], at any text size. */
@Composable
internal fun settingsSearchButtonSpace(): Dp = buttonHeight() + BUTTON_MARGIN * 2

/** Grows with the text, so the space the list leaves can be known without measuring the button. */
@Composable
private fun buttonHeight(): Dp {
    val line = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
    return maxOf(56.dp, line + 32.dp)
}

private val BUTTON_MARGIN = 16.dp
