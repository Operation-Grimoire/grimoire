package io.grimoire.app.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/**
 * Horizontally scrolling row of genre chips, shared by the novel-detail and
 * NovelUpdates series screens so genres render consistently.
 *
 * The chips have no tap action, so they don't react to one. [onLongPress] is a
 * shortcut to edit the genres on the novel-detail screen.
 */
@Composable
fun GenreChips(
    genres: List<String>,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        genres.forEach { genre ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .heightIn(min = 28.dp)
                    .then(
                        if (onLongPress != null) {
                            Modifier.pointerInput(onLongPress) {
                                detectTapGestures(onLongPress = { onLongPress() })
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Text(genre, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
