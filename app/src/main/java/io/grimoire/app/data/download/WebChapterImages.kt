package io.grimoire.app.data.download

import android.content.Context
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.app.util.imageUrl
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Publish and prune under the same Room serialization as content, exports and address moves. */
@Singleton
class WebChapterImages @Inject constructor(
    @ApplicationContext context: Context,
    private val database: AppDatabase,
    private val images: ChapterImageStore,
    private val reader: ActiveReaderTracker,
    private val playback: dagger.Lazy<TtsPlaybackManager>,
) {
    private val cleaned = File(context.noBackupFilesDir, "web-images-cleaned")

    suspend fun save(chapter: ChapterEntity, pages: List<NovelPage>, revision: String) {
        // Text alone never starts a fetch. Only look up its row below if there are old images to prune.
        if (pages.any { it.imageUrl != null } && !database.chapterDao().canFetch(chapter)) return
        images.stageImages(pages) { staged ->
            val directory = chapterImages(images.rootDir, chapter.novelId, chapter.url)
            if (staged == null && !directory.isDirectory) return@stageImages
            database.withTransaction {
                val novel = database.novelDao().getById(chapter.novelId) ?: return@withTransaction
                val state = database.chapterDownloadStateDao().find(chapter.id)
                if (state?.cacheRevision != revision || state.committedAttemptId == null) return@withTransaction
                val current = database.chapterDao().downloadCandidates(novel.sourceId, novel.url, chapter.url).singleOrNull()
                if (current?.id != chapter.id || database.chapterDao().restricted(novel.id, chapter.url)) return@withTransaction
                if (staged != null) {
                    directory.mkdirs()
                    if (!moveImageFiles(staged, File(directory, "revision-" + revision.sha256()))) return@withTransaction
                }
                if (!directory.isDirectory) return@withTransaction
                // The reader may still be showing a previous revision. Leave it until a cold start.
                if (inUse(novel.id, novel.url) || reader.isActive(chapter.id) ||
                    database.chapterProtectionDao().holdsImages(novel.id, chapter.url) ||
                    !pruneWebImages(directory, state.cacheRevision, revision)
                ) cleaned.delete()
            }
        }
    }

    private fun inUse(id: Long, url: String) = reader.bookIsOpen(url) || playback.get().usesBook(id)

    /** One pass for older versions, repeated only if an open book or failed removal deferred work. */
    suspend fun cleanPreviousVersions() = withContext(Dispatchers.IO) {
        if (cleaned.exists()) return@withContext
        val root = images.rootDir
        val ids = if (root.exists()) {
            root.list()?.mapNotNull(String::toLongOrNull) ?: return@withContext
        } else emptyList()
        var complete = true
        for (id in ids) database.withTransaction {
            val novel = database.novelDao().getById(id) ?: return@withTransaction
            if (novel.sourceId <= 0 || database.novelDao().original(id) != null) return@withTransaction
            if (inUse(id, novel.url) || id in images.novelsWithMoves()) {
                complete = false
                return@withTransaction
            }
            val retained = database.chapterProtectionDao().imageAddresses(id).toSet()
            for (row in database.chapterDownloadStateDao().webImages(id)) {
                if (row.url in retained) continue
                if (reader.isActive(row.id) ||
                    !pruneWebImages(chapterImages(root, id, row.url), row.cacheRevision)
                ) complete = false
            }
        }
        if (complete) cleaned.createNewFile()
    }
}
