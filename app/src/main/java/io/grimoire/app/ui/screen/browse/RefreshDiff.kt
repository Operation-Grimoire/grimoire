package io.grimoire.app.ui.screen.browse

import io.grimoire.app.data.local.entity.ChapterEntity

/**
 * The subset of [newChapters] the user asked to be told about: readable chapters are
 * gated by [notifyOnNewChapters], locked ones by [notifyOnNewLockedChapters] — the
 * same split the background sync notification applies per novel.
 */
internal fun filterNotifiableChapters(
    newChapters: List<ChapterEntity>,
    notifyOnNewChapters: Boolean,
    notifyOnNewLockedChapters: Boolean,
): List<ChapterEntity> = newChapters.filter { ch ->
    if (ch.locked) notifyOnNewLockedChapters else notifyOnNewChapters
}
