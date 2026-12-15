package io.grimoire.app.data.book

import io.grimoire.app.data.local.entity.ChapterEntity

/**
 * Matches a re-imported book's chapters ([titles], in document order) to the
 * [previous] rows stored for the novel, so read state survives a re-import.
 * Returns a list aligned with [titles]: the prior row each chapter inherits
 * state from, or null when it starts unread.
 *
 * Chapter URLs are positional ("$novelUrl/$index"), so a purely index-keyed
 * carry-over misattributes read state whenever a new edition shifts chapter
 * offsets — an added prologue makes every following chapter inherit its
 * predecessor's state. Titles are the stable identity: match by title first
 * (only when the title is unique on both sides), and fall back to position
 * only when the chapter count is unchanged, i.e. there is no evidence of a
 * shift. A chapter matched by neither rule inherits nothing rather than
 * guessing.
 *
 * [urls] are the chapters' URLs where a URL does not depend on position: in a local
 * EPUB keyed by its file. Such a URL is the same chapter, whatever its title says.
 */
internal fun matchPreviousBookChapters(
    previous: List<ChapterEntity>,
    titles: List<String>,
    urls: List<String> = emptyList(),
): List<ChapterEntity?> {
    if (previous.isEmpty()) return List(titles.size) { null }
    // chapterNumber is index + 1 from the original import, so this restores
    // document order regardless of how the DAO returned the rows.
    val ordered = previous.sortedBy { it.chapterNumber }
    val result = arrayOfNulls<ChapterEntity>(titles.size)
    val claimed = BooleanArray(ordered.size)

    val prevIndexByTitle = ordered.indices.asSequence()
        .filter { ordered[it].name.isNotBlank() }
        .groupBy { ordered[it].name.trim() }
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }
    val titleCounts = titles.groupingBy { it.trim() }.eachCount()

    val prevIndexByUrl = if (urls.isEmpty()) emptyMap() else ordered.indices.associateBy { ordered[it].url }
    urls.forEachIndexed { i, url ->
        val at = prevIndexByUrl[url] ?: return@forEachIndexed
        result[i] = ordered[at]
        claimed[at] = true
    }

    titles.forEachIndexed { i, raw ->
        val title = raw.trim()
        if (result[i] != null || title.isEmpty() || titleCounts[title] != 1) return@forEachIndexed
        val at = prevIndexByTitle[title]?.takeUnless { claimed[it] } ?: return@forEachIndexed
        result[i] = ordered[at]
        claimed[at] = true
    }

    if (ordered.size == titles.size) {
        for (i in titles.indices) {
            if (result[i] == null && !claimed[i]) {
                result[i] = ordered[i]
                claimed[i] = true
            }
        }
    }
    return result.toList()
}
