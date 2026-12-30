package io.grimoire.app.data.backup

import android.content.res.Resources
import io.grimoire.app.R

internal fun Resources.restoredCounts(novels: Int, chapters: Int) = getString(
    R.string.backup_restored,
    getQuantityString(R.plurals.novel_count, novels, novels),
    getQuantityString(R.plurals.history_chapter_count, chapters, chapters),
)
