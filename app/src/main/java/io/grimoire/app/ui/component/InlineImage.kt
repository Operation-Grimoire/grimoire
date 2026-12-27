package io.grimoire.app.ui.component

import android.util.LruCache
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.CachePolicy
import io.grimoire.app.R

internal val LocalPrivateReading = androidx.compose.runtime.compositionLocalOf { false }

internal fun ImageRequest.Builder.forReading(private: Boolean) = apply {
    if (private) {
        diskCachePolicy(CachePolicy.DISABLED)
        memoryCachePolicy(CachePolicy.DISABLED)
    }
}

internal const val IMAGE_FADE_MS = 200
private const val UNKNOWN_RATIO = 3f / 2f

/** Shapes of the images seen lately, so one that comes back into view has its room at once. */
private val ratios = LruCache<String, Float>(500)

/** Loading state of one illustration in the text: its shape, and whether it has to be tried again. */
internal class InlineImageState(private val model: String, private val private: Boolean = false) {
    var ratio by mutableFloatStateOf(ratios.get(model) ?: UNKNOWN_RATIO)
        private set
    var failed by mutableStateOf(false)
        private set
    var shown by mutableStateOf(false)
        private set
    internal var attempt by mutableIntStateOf(0)
        private set

    fun retry() {
        failed = false
        attempt++
    }

    internal fun loaded(width: Float, height: Float) {
        failed = false
        shown = true
        if (width > 0f && height > 0f) {
            ratio = width / height
            if (!private) ratios.put(model, ratio)
        }
    }

    internal fun fail() { failed = true }
}

@Composable
internal fun rememberInlineImageState(model: String): InlineImageState {
    val private = LocalPrivateReading.current
    return remember(model, private) { InlineImageState(model, private) }
}

/**
 * The room of an illustration, kept from the start so that the text around it stays where it is.
 * [content] fills it, and gives way to a way to try again after a failure.
 */
@Composable
internal fun InlineImageFrame(state: InlineImageState, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.aspectRatio(state.ratio), contentAlignment = Alignment.Center) {
        content()
        if (state.failed) Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.image_load_failed),
                style = MaterialTheme.typography.bodySmall,
                color = LocalContentColor.current,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = state::retry) { Text(stringResource(R.string.action_retry), color = LocalContentColor.current) }
        }
    }
}

@Composable
internal fun InlineImage(model: String, contentDescription: String?, state: InlineImageState, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val private = LocalPrivateReading.current
    val request = remember(model, state.attempt, private) {
        ImageRequest.Builder(context)
            .data(model)
            .forReading(private)
            .crossfade(IMAGE_FADE_MS)
            // Coil ignores a request equal to the one that failed. The number is no part of its cache key.
            .setParameter("attempt", state.attempt, memoryCacheKey = null)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.FillWidth,
        onSuccess = { state.loaded(it.painter.intrinsicSize.width, it.painter.intrinsicSize.height) },
        onError = { state.fail() },
        modifier = modifier.fillMaxSize(),
    )
}
