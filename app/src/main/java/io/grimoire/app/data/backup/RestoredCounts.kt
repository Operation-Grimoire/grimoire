package io.grimoire.app.data.backup

import android.content.res.Resources
import io.grimoire.app.R

internal fun Resources.restoredCounts(novels: Int, chapters: Int, reviewed: Int = 0) = getString(
    R.string.backup_restored,
    getQuantityString(R.plurals.novel_count, novels, novels),
    getQuantityString(R.plurals.history_chapter_count, chapters, chapters),
) + reviewSummary(reviewed)

internal fun Resources.reviewSummary(reviewed: Int) = if (reviewed == 0) "" else
    "\n" + getString(R.string.backup_review_count, reviewed) + " " + getString(R.string.backup_review_hint)

internal fun Resources.incompleteSummary(message: String, keptComplete: Boolean = false): String? {
    if (!message.startsWith(INCOMPLETE)) return null
    val count = message.removePrefix(INCOMPLETE).substringBefore(':').toIntOrNull() ?: return null
    return getString(incompleteNotice(keptComplete), count) +
        if (message.endsWith(":review")) " " + getString(R.string.backup_review_hint) else ""
}
