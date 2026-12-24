package io.grimoire.app.ui.screen.settings.data

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.grimoire.app.R
import io.grimoire.app.data.storage.StorageBreakdown

/**
 * What takes up storage, in the order of the bar. The colors only tell the parts apart. Each pair
 * of neighbours was checked for color blindness in both modes, so keep the order.
 */
internal enum class StoragePart(@param:StringRes val title: Int, val light: Color, val dark: Color) {
    Downloads(R.string.more_downloads, Color(0xFF257DE0), Color(0xFF338CED)),
    BookFiles(R.string.data_book_files, Color(0xFFF47230), Color(0xFFE76624)),
    LibraryData(R.string.data_database, Color(0xFF00B894), Color(0xFF00A888)),
    Covers(R.string.data_cover_cache, Color(0xFFF2A600), Color(0xFFD28E05)),
    Extensions(R.string.data_extensions, Color(0xFFEE7FAC), Color(0xFFE24D8B)),
    InstallerFiles(R.string.data_installer_files, Color(0xFF008A17), Color(0xFF0AAC23)),
}

internal fun StorageBreakdown.bytesOf(part: StoragePart): Long = when (part) {
    StoragePart.Downloads -> downloadedTextBytes + downloadedImageBytes
    StoragePart.BookFiles -> bookFileBytes
    // Downloaded text is stored in the database, and is counted with the downloads.
    StoragePart.LibraryData -> (databaseBytes - downloadedTextBytes).coerceAtLeast(0)
    StoragePart.Covers -> coverCacheBytes
    StoragePart.Extensions -> privateExtensionsBytes
    StoragePart.InstallerFiles -> installerBytes
}

/** All of [StoragePart], each byte once. */
internal val StorageBreakdown.usedBytes: Long get() = StoragePart.entries.sumOf { bytesOf(it) }

/**
 * One bar of all storage used, with a legend. Both are there while [breakdown] is still null, so
 * nothing below moves when it arrives. The sizes are in the list below; a screen reader hears them here.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StorageUsageBar(breakdown: StorageBreakdown?, bytes: (Long) -> String, modifier: Modifier = Modifier) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val sizes = StoragePart.entries.map { breakdown?.bytesOf(it) ?: 0L }
    val description = StoragePart.entries.zip(sizes).filter { it.second > 0 }
        .map { (part, size) -> stringResource(R.string.settings_value_named, stringResource(part.title), bytes(size)) }
        .joinToString("\n")

    Column(
        modifier.clearAndSetSemantics { if (description.isNotEmpty()) contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Canvas(Modifier.fillMaxWidth().height(12.dp)) {
            if (sizes.all { it == 0L }) drawRect(track)
            var start = 0f
            storageBarWidths(sizes, size.width, gap = 2.dp.toPx(), minimum = 4.dp.toPx()).forEachIndexed { index, width ->
                if (width == 0f) return@forEachIndexed
                val left = if (layoutDirection == LayoutDirection.Rtl) size.width - start - width else start
                val part = StoragePart.entries[index]
                drawRect(if (isDark) part.dark else part.light, Offset(left, 0f), Size(width, size.height))
                start += width + 2.dp.toPx()
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StoragePart.entries.forEach { part ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Canvas(Modifier.size(12.dp)) { drawRect(if (isDark) part.dark else part.light) }
                    Text(
                        stringResource(part.title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * The width of each part in a bar of [width], with [gap] between the parts that are there. A part
 * too small to see gets [minimum], which the larger ones give up.
 */
internal fun storageBarWidths(sizes: List<Long>, width: Float, gap: Float, minimum: Float): List<Float> {
    val count = sizes.count { it > 0 }
    val room = width - gap * (count - 1)
    if (count == 0 || room <= minimum * count) return sizes.map { if (it > 0) (room / count).coerceAtLeast(0f) else 0f }
    var small = emptySet<Int>()
    while (true) {
        val large = sizes.indices.filter { sizes[it] > 0 && it !in small }
        val perByte = (room - minimum * small.size) / large.sumOf { sizes[it].toDouble() }
        val tooSmall = large.filter { sizes[it] * perByte < minimum }
        if (tooSmall.isEmpty()) {
            return sizes.indices.map {
                when {
                    sizes[it] <= 0 -> 0f
                    it in small -> minimum
                    else -> (sizes[it] * perByte).toFloat()
                }
            }
        }
        small = small + tooSmall
    }
}
