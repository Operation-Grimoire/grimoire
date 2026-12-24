package io.grimoire.app.ui.component

import io.grimoire.app.R
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

/** "Filters" in a top bar. It takes the accent color while a filter is [active]. */
@Composable
internal fun FiltersButton(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (active) MaterialTheme.colorScheme.primary else LocalContentColor.current,
        ),
        modifier = modifier.semantics { selected = active },
    ) { Text(stringResource(R.string.source_browse_filters), maxLines = 1) }
}
