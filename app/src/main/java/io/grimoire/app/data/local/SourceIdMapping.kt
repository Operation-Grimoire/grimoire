package io.grimoire.app.data.local

import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.NovelEntity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val SOURCE_ID_MIGRATION_KEY_PREFIX = "source_ids_pkg_derived_"
internal const val SOURCE_ID_MIGRATION_KEY = SOURCE_ID_MIGRATION_KEY_PREFIX + "v2"

/** [epub] says whether its books are whole EPUB files. Null when the source cannot be loaded. */
internal data class InstalledSourceIdentity(val id: Long, val baseUrl: String?, val epub: Boolean? = null)
internal data class SourceIdChange(val novelId: Long, val sourceId: Long)
internal data class SourceIdMigrationPlan(val changes: List<SourceIdChange>, val unresolved: Int) {
    val complete: Boolean get() = unresolved == 0
}

internal fun resolveSourceId(sourceId: Long, novelUrl: String, sources: List<InstalledSourceIdentity>): Long? {
    if (sourceId == LOCAL_SOURCE_ID || sources.any { it.id == sourceId }) return sourceId
    val host = novelUrl.toHttpUrlOrNull()?.host ?: return null
    return sources.singleOrNull { it.baseUrl?.toHttpUrlOrNull()?.host == host }?.id
}

/** Match a unique book across libraries. If either side has siblings, only exact IDs are safe. */
internal fun restoreSourceIds(
    keys: List<Pair<Long, String>>,
    sources: List<InstalledSourceIdentity>,
    existing: Set<Pair<Long, String>> = emptySet(),
): Map<Pair<Long, String>, Long> {
    fun resolved(key: Pair<Long, String>) = (resolveSourceId(key.first, key.second, sources) ?: key.first) to key.second

    val saved = keys.associateWith(::resolved)
    val counts = saved.values.groupingBy { it }.eachCount()
    val local = existing.groupBy(::resolved)
    return saved.mapValues { (key, target) ->
        val matches = local[target].orEmpty()
        when {
            counts.getValue(target) > 1 || matches.size > 1 -> key.first
            // A device may still have a legacy ID. Only the migration changes it.
            else -> matches.singleOrNull()?.first ?: target.first
        }
    }
}

internal fun planSourceIdMigration(
    novels: List<NovelEntity>,
    sources: List<InstalledSourceIdentity>,
): SourceIdMigrationPlan {
    val resolved = novels.map { it to resolveSourceId(it.sourceId, it.url, sources) }
    val targetCounts = resolved.mapNotNull { (novel, target) -> target?.let { it to novel.url } }
        .groupingBy { it }.eachCount()
    val changes = mutableListOf<SourceIdChange>()
    var unresolved = 0
    for ((novel, target) in resolved) {
        when {
            target == null -> unresolved++
            target == novel.sourceId -> Unit
            // Preserve conflicting rows rather than discard either set of reading state.
            targetCounts[target to novel.url] != 1 -> unresolved++
            else -> changes += SourceIdChange(novel.id, target)
        }
    }
    return SourceIdMigrationPlan(changes, unresolved)
}
