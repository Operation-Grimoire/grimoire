package io.grimoire.app.data.download

import android.content.Context
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.network.defaultOkHttpClient
import io.grimoire.app.util.imageUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists chapter illustrations to internal storage so downloaded chapters render
 * offline instead of re-fetching them from the network.
 *
 * Files are keyed by novel id and chapter URL. When a refresh gives a chapter another
 * URL, they move with it ([noteMoves], [finishMoves]).
 */
@Singleton
class ChapterImageStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    // Reuse the extension network stack so illustrations carry the same WebView
    // cf_clearance cookie + User-Agent as the chapter text request.
    private val httpClient by lazy { defaultOkHttpClient() }

    internal val rootDir: File
        get() = File(context.filesDir, "chapter_images")

    private val maintenance by lazy { ImageFileMaintenance(rootDir) }
    private val imageMoves by lazy { ImageMoves(rootDir, File(context.filesDir, "chapter_image_moves")) }

    private fun chapterDir(novelId: Long, chapterUrl: String, revision: String? = null): File {
        val chapter = chapterImages(rootDir, novelId, chapterUrl)
        return if (revision == null) chapter else File(chapter, "revision-${revision.sha256()}")
    }

    /** Stage privately. A chapter can move or be downloaded again during a slow fetch. */
    internal suspend fun stageImages(pages: List<NovelPage>, publish: suspend (File?) -> Unit) {
        val images = pages.mapIndexedNotNull { index, page -> page.imageUrl?.let { index to it } }.toMap()
        if (images.isEmpty()) return publish(null)
        withContext(Dispatchers.IO) {
            maintenance.prepare()
            rootDir.mkdirs()
            val staged = java.nio.file.Files.createTempDirectory(rootDir.toPath(), "staging-").toFile()
            try {
                updateImageFiles(staged, images.keys) { index, destination ->
                    httpClient.newCall(Request.Builder().url(images.getValue(index)).build()).execute().use { response ->
                        val body = response.body
                        if (!response.isSuccessful || body == null) throw IOException("Image download failed")
                        writeImageAtomically(destination, body.contentLength()) { output ->
                            body.byteStream().copyTo(output)
                        }
                    }
                }
                publish(staged)
            } finally {
                staged.deleteRecursively()
            }
        }
    }

    /**
     * Persists already-in-hand illustration bytes for a chapter (e.g. images
     * unpacked from an imported EPUB). Uses the same layout as web chapters
     * so [localImageUri] resolves them the same way, but skips the HTTP fetch
     * because the bytes are already available.
     */
    suspend fun saveLocalImages(
        novelId: Long,
        chapterUrl: String,
        images: List<Pair<Int, () -> ByteArray>>,
        revision: String? = null,
    ) {
        if (images.isEmpty()) return
        val indexed = images.toMap()
        withContext(Dispatchers.IO) {
            maintenance.prepare()
            updateImageFiles(chapterDir(novelId, chapterUrl, revision), indexed.keys, required = true) { index, destination ->
                val bytes = indexed.getValue(index)()
                writeImageAtomically(destination, bytes.size.toLong()) { it.write(bytes) }
            }
        }
    }

    /** A `file://` URI for a saved illustration, or null when it was not downloaded. */
    fun localImageUri(novelId: Long, chapterUrl: String, index: Int, revision: String? = null): String? =
        localImageFile(novelId, chapterUrl, index, revision)?.let { Uri.fromFile(it).toString() }

    /** The on-disk [File] for a saved illustration, or null when it was not downloaded. */
    fun localImageFile(novelId: Long, chapterUrl: String, index: Int, revision: String? = null): File? =
        File(chapterDir(novelId, chapterUrl, revision), index.toString()).takeIf { it.isFile }

    /**
     * Notes the chapters that are about to get another address, from old to new. Call it before the
     * database changes, and [finishMoves] when it has.
     */
    suspend fun noteMoves(novelId: Long, moves: Map<String, String>) {
        withContext(Dispatchers.IO) { imageMoves.note(novelId, moves) }
    }

    /** Novels whose illustrations did not follow yet, because the app was closed during a refresh. */
    suspend fun novelsWithMoves(): List<Long> = withContext(Dispatchers.IO) { imageMoves.novels() }

    /** Illustrations follow their chapters, which have the addresses [current] now. */
    suspend fun finishMoves(novelId: Long, current: Set<String>) {
        val failed = withContext(Dispatchers.IO) { imageMoves.finish(novelId, current) }
        if (failed > 0) Log.w("ChapterImageStore", "Illustrations of $failed chapters of novel $novelId did not move")
    }

    /** Removes the saved illustrations for a single chapter. */
    suspend fun deleteChapter(novelId: Long, chapterUrl: String) {
        withContext(Dispatchers.IO) { chapterDir(novelId, chapterUrl).deleteRecursively() }
    }

    /** Removes the illustrations a chapter had before its content got [revision]. */
    suspend fun deleteOtherRevisions(novelId: Long, chapterUrl: String, revision: String?) {
        withContext(Dispatchers.IO) {
            val kept = revision?.let { chapterDir(novelId, chapterUrl, it) } ?: return@withContext
            kept.parentFile?.listFiles().orEmpty().forEach { if (it != kept) it.deleteRecursively() }
        }
    }

    /** Removes the saved illustrations for every chapter of a novel. */
    suspend fun deleteNovel(novelId: Long) {
        withContext(Dispatchers.IO) { File(rootDir, novelId.toString()).deleteRecursively() }
    }

    /** Total bytes and file count of every saved illustration, for the Data screen. */
    suspend fun usage(): ImageStoreUsage = withContext(Dispatchers.IO) {
        maintenance.usage()
    }

}

data class ImageStoreUsage(val bytes: Long, val fileCount: Int)
