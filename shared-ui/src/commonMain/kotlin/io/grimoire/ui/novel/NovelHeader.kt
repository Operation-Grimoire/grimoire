package io.grimoire.ui.novel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.ui.component.localizedDisplayName
import io.grimoire.ui.icon.*
import io.grimoire.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

/** Header fields a platform can let the user edit. */
enum class HeaderField { TITLE, AUTHOR, STATUS }

/**
 * Novel details header: cover, title, author, then status, rating, source and language as
 * plain lines. The cover is a platform slot; [onEditField] enables long-press editing where
 * supported. An imported book passes its [formatLabel] ("EPUB") instead of a source.
 */
@Composable
fun NovelHeaderContent(
    novel: Novel,
    cover: @Composable (Modifier) -> Unit,
    sourceName: String = "",
    formatLabel: String? = null,
    sourceMissing: Boolean = false,
    missingSourceName: String? = null,
    onSourceMissingClick: () -> Unit = {},
    overridden: (HeaderField) -> Boolean = { false },
    onEditField: ((HeaderField) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        cover(
            Modifier
                .width(140.dp)
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(8.dp)),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            EditableLine(HeaderField.TITLE, overridden, onEditField) { lineModifier ->
                Text(novel.title, style = MaterialTheme.typography.titleLarge, modifier = lineModifier)
            }
            novel.author?.takeIf { it.isNotBlank() }?.let { author ->
                EditableLine(HeaderField.AUTHOR, overridden, onEditField) { lineModifier ->
                    Text(
                        author,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = lineModifier,
                    )
                }
            }
            if (novel.status != NovelStatus.UNKNOWN) {
                EditableLine(HeaderField.STATUS, overridden, onEditField) { lineModifier ->
                    Text(novel.status.localizedDisplayName(), style = MaterialTheme.typography.bodyMedium, modifier = lineModifier)
                }
            }
            val rating = novel.rating
            if (rating != null) HeaderFact(novelRatingText(rating, sourceName))
            when {
                // Extension gone: name the source when the repo index still knows it,
                // so it's clear which one to reinstall.
                sourceMissing -> MissingSourceChip(missingSourceName, onSourceMissingClick)
                formatLabel != null -> HeaderFact(formatLabel)
                sourceName.isNotBlank() -> {
                    // The rating line already says which source this is.
                    if (rating == null) HeaderFact(sourceName)
                    val language = novel.language
                    if (language != Language.UNKNOWN && language != Language.MULTI) HeaderFact(language.displayName)
                }
            }
        }
    }
}

/** "4.3 out of 5 on [sourceName]", so a rating always says whose it is and what it is out of. */
@Composable
fun novelRatingText(rating: Float, sourceName: String = ""): String {
    val value = String.format(Locale.getDefault(), "%.1f", rating.coerceIn(0f, 5f))
    return if (sourceName.isBlank()) {
        stringResource(Res.string.novel_rating_out_of_five, value)
    } else {
        stringResource(Res.string.novel_rating_out_of_five_on, value, sourceName)
    }
}

@Composable
private fun HeaderFact(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@Composable
private fun EditableLine(
    field: HeaderField,
    overridden: (HeaderField) -> Boolean,
    onEditField: ((HeaderField) -> Unit)?,
    content: @Composable (Modifier) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        content(Modifier.weight(1f, fill = false).longPressToEdit(field, onEditField))
        OverrideIndicator(overridden(field)) { onEditField?.invoke(field) }
    }
}

@Composable
private fun MissingSourceChip(sourceName: String?, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                AppIcons.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(16.dp),
            )
            Text(
                sourceName?.let { stringResource(Res.string.novel_source_uninstalled_named, it) }
                    ?: stringResource(Res.string.novel_source_uninstalled),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Long-press a metadata field to edit it. A tap shows no reaction, since it does nothing. */
private fun Modifier.longPressToEdit(field: HeaderField, onEdit: ((HeaderField) -> Unit)?): Modifier =
    if (onEdit == null) this
    else pointerInput(field, onEdit) { detectTapGestures(onLongPress = { onEdit(field) }) }

/**
 * Says next to a metadata field that the user has overridden it (#152).
 * Tapping it opens that field's edit sheet. Renders nothing when [overridden] is false.
 */
@Composable
fun OverrideIndicator(overridden: Boolean, onClick: () -> Unit) {
    if (!overridden) return
    val change = stringResource(Res.string.novel_metadata_edited)
    Text(
        stringResource(Res.string.novel_edited),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = change }
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
