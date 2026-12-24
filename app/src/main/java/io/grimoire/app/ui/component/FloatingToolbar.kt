package io.grimoire.app.ui.component

import io.grimoire.app.R
import io.grimoire.ui.component.PlainTooltipIconButton
import io.grimoire.ui.icon.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The pill that floats at the bottom centre of a page, in reach of a thumb. */
@Composable
internal fun FloatingToolbar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            content = content,
        )
    }
}

/** An action of the bars whose icon alone would not say what it does. */
@Composable
internal fun LabeledBarButton(
    icon: @Composable () -> Unit,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
    ) {
        icon()
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The pill's Filter button. A dot says that a filter is on. */
@Composable
internal fun FilterBarButton(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    LabeledBarButton(
        icon = {
            BadgedBox(badge = { if (active) Badge() }) {
                Icon(AppIcons.FilterList, contentDescription = null)
            }
        },
        label = stringResource(R.string.library_filter_tab),
        onClick = onClick,
        modifier = modifier,
    )
}

/** The pill's Search button, whose icon says enough. */
@Composable
internal fun SearchBarButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.action_search)
    PlainTooltipIconButton(onClick = onClick, tooltip = label, modifier = modifier) {
        Icon(AppIcons.Search, contentDescription = label)
    }
}
