package io.grimoire.reading.sync

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Deterministic v1 client-side export of an account's synced records. Android and
 * Desktop serialize the same account state to identical JSON bundles.
 */
data class AccountExport(
    val formatVersion: Int = FORMAT_VERSION,
    /** RFC 3339 UTC timestamp of the service response that completed the export. */
    val exportedAt: String,
    val novels: List<SyncRecord.Novel>,
    val categories: List<SyncRecord.Category>,
    val chapterStates: List<SyncRecord.ChapterState>,
    val resumes: List<SyncRecord.Resume> = emptyList(),
    val repos: List<SyncRecord.Repo> = emptyList(),
    val sources: List<SyncRecord.Source> = emptyList(),
) {
    /** All exported records in stable deterministic order: categories, novels, chapter states, resumes, repos, sources. */
    val records: List<SyncRecord> get() = categories + novels + chapterStates + resumes + repos + sources

    /** Encodes this export as a deterministic JSON string. */
    fun toJson(pretty: Boolean = true): String {
        val payload = toJsonObject()
        return if (pretty) PRETTY_JSON.encodeToString(JsonObject.serializer(), payload)
        else COMPACT_JSON.encodeToString(JsonObject.serializer(), payload)
    }

    internal fun toJsonObject(): JsonObject = buildJsonObject {
        put("formatVersion", formatVersion)
        put("exportedAt", exportedAt)
        putJsonObject("records") {
            putJsonArray("categories") { categories.forEach { add(categoryRecordJson(it)) } }
            putJsonArray("novels") { novels.forEach { add(novelRecordJson(it)) } }
            putJsonArray("chapterStates") { chapterStates.forEach { add(chapterStateRecordJson(it)) } }
            putJsonArray("resumes") { resumes.forEach { add(resumeRecordJson(it)) } }
            if (repos.isNotEmpty()) putJsonArray("repos") { repos.forEach { add(repoRecordJson(it)) } }
            if (sources.isNotEmpty()) putJsonArray("sources") { sources.forEach { add(sourceRecordJson(it)) } }
        }
    }

    companion object {
        const val FORMAT_VERSION = 1

        @OptIn(ExperimentalSerializationApi::class)
        private val PRETTY_JSON = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }
        private val COMPACT_JSON = Json {
            prettyPrint = false
        }
    }
}

/**
 * Exports an account's full synced library by paginating [SyncRemote.pull] from the
 * beginning (`cursor = null`) until [PullResponse.upToDate] is true.
 *
 * Records are deduplicated by [RecordRef] (applying deletions seen mid-export) and
 * sorted deterministically so Android and Desktop produce identical export bundles.
 */
suspend fun exportAccount(
    syncRemote: SyncRemote,
    deviceId: String,
    pageSize: Int = 500,
): AccountExport {
    require(pageSize > 0) { "Page size must be positive" }
    val collected = LinkedHashMap<RecordRef, SyncRecord>()
    var cursor: String? = null
    var restarted = false
    var serverTime = 0L

    while (true) {
        val page = try {
            syncRemote.pull(deviceId, cursor, pageSize)
        } catch (failure: SyncRemoteException) {
            if (failure.failure != RemoteFailure.CURSOR_EXPIRED || cursor == null || restarted) throw failure
            restarted = true
            cursor = null
            collected.clear()
            continue
        }
        val pageRecords = if (page.blocks.isEmpty()) page.changes else page.changes + page.blocks.flatMap { it.expand() }
        if (!page.upToDate && pageRecords.isEmpty() && page.cursor == cursor) {
            throw SyncRemoteException(RemoteFailure.INVALID, "The pull does not move")
        }
        for (record in pageRecords) {
            when (record) {
                is SyncRecord.Deleted -> collected.remove(record.ref)
                is SyncRecord.Other -> Unit
                is SyncRecord.Novel, is SyncRecord.Category, is SyncRecord.ChapterState,
                is SyncRecord.Resume, is SyncRecord.Repo, is SyncRecord.Source ->
                    collected[record.ref] = record
            }
        }
        serverTime = page.serverTime
        cursor = page.cursor
        if (page.upToDate) break
    }

    val categories = collected.values
        .filterIsInstance<SyncRecord.Category>()
        .sortedBy { it.categoryId }
    val novels = collected.values
        .filterIsInstance<SyncRecord.Novel>()
        .sortedBy { it.novelId }
    val chapterStates = collected.values
        .filterIsInstance<SyncRecord.ChapterState>()
        .sortedWith(compareBy({ it.novelId }, { it.chapterId }))
    val resumes = collected.values
        .filterIsInstance<SyncRecord.Resume>()
        .sortedBy { it.novelId }
    val repos = collected.values
        .filterIsInstance<SyncRecord.Repo>()
        .sortedBy { it.repoId }
    val sources = collected.values
        .filterIsInstance<SyncRecord.Source>()
        .sortedBy { it.sourceId }

    return AccountExport(
        formatVersion = AccountExport.FORMAT_VERSION,
        exportedAt = timeText(serverTime),
        novels = novels,
        categories = categories,
        chapterStates = chapterStates,
        resumes = resumes,
        repos = repos,
        sources = sources,
    )
}
