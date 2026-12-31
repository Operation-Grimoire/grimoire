package io.grimoire.app.ui.component

import io.grimoire.ui.icon.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

/**
 * A novel's cover, cropped to 2:3. A book icon stands in when there is no cover or it fails to
 * load, so a row, card or page never shows a hole. The title always sits next to the cover, so
 * the image stays silent for screen readers unless a [contentDescription] is given.
 *
 * [modifier] sets the width and shape; see [NovelCoverThumbnail] for the size lists use.
 */
@Composable
fun NovelCover(model: Any?, modifier: Modifier = Modifier, contentDescription: String? = null) {
    var failed by remember(model) { mutableStateOf(model == null) }
    Box(
        modifier = modifier
            .aspectRatio(2f / 3f)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (failed) {
            Icon(
                AppIcons.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(0.4f).aspectRatio(1f),
            )
        }
        if (model != null) {
            AsyncImage(
                model = model,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onSuccess = { failed = false },
                onError = { failed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** [NovelCover] at the size every list row uses. */
@Composable
fun NovelCoverThumbnail(model: Any?, modifier: Modifier = Modifier, width: Dp = 40.dp) {
    NovelCover(model, modifier.width(width).clip(MaterialTheme.shapes.extraSmall))
}
