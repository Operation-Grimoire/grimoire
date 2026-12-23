package io.grimoire.app.ui.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.grimoire.app.R
import io.grimoire.ui.icon.*

/**
 * Cover of a novel in a catalog (source browse, global search, NovelUpdates).
 * Always 2:3 and cropped, so grids line up. A bookmark badge marks novels that
 * are already in the library.
 */
@Composable
internal fun CatalogNovelCover(
    coverUrl: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    inLibrary: Boolean = false,
) {
    Box(
        modifier
            .aspectRatio(2f / 3f)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        AsyncImage(
            model = coverUrl,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        if (inLibrary) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall)
                    .padding(4.dp),
            ) {
                Icon(
                    AppIcons.Bookmark,
                    contentDescription = stringResource(R.string.content_description_in_library),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** [CatalogNovelCover] with the title, and a rating when there is one, underneath. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CatalogNovelCard(
    title: String,
    coverUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    inLibrary: Boolean = false,
    rating: Float? = null,
    onLongClick: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CatalogNovelCover(
            coverUrl = coverUrl,
            // The title is right below, so the cover adds nothing for a screen reader.
            contentDescription = null,
            inLibrary = inLibrary,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (rating != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    AppIcons.Star,
                    contentDescription = stringResource(R.string.content_description_rating),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    "%.1f".format(rating),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
