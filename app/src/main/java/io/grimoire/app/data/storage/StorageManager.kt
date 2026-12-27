package io.grimoire.app.data.storage

import android.content.Context
import android.os.StatFs
import coil.imageLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.download.ImageStoreUsage
import io.grimoire.app.data.local.TransientNovelPruner
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** The sizes of the app's files, which are cheap to read however much is saved in them. */
data class StorageFiles(
    val chapterImageBytes: Long,
    /** The original files of imported EPUBs. */
    val bookFileBytes: Long,
    val coverCacheBytes: Long,
    /** With the text of downloaded chapters, which is stored in the database. */
    val databaseBytes: Long,
    val installerBytes: Long,
    val privateExtensionsBytes: Long,
) {
    /** All storage Grimoire uses, the same number wherever the app shows it. */
    val usedBytes: Long
        get() = chapterImageBytes + bookFileBytes + coverCacheBytes + databaseBytes + installerBytes + privateExtensionsBytes
}

/** A point-in-time snapshot of where the app's storage is going. */
data class StorageBreakdown(
    val files: StorageFiles,
    val libraryNovels: Int,
    val libraryChapters: Int,
    val browseNovels: Int,
    val downloadedTextCount: Int,
    /** An estimate: the characters of all downloaded chapters. */
    private val downloadedTextLength: Long,
    val downloadedImageCount: Int,
    val installerCount: Int,
    val deviceFreeBytes: Long,
    val deviceTotalBytes: Long,
    val removed: RemovedFiles = RemovedFiles(),
) {
    /** Never more than the database that holds the text. */
    val downloadedTextBytes: Long get() = downloadedTextLength.coerceAtMost(files.databaseBytes)

    val keptTextBytes get() = (downloadedTextBytes - removed.text).coerceAtLeast(0L)
    val keptImageBytes get() = (files.chapterImageBytes - removed.images).coerceAtLeast(0L)
    val keptBookBytes get() = (files.bookFileBytes - removed.originals - removed.covers).coerceAtLeast(0L)

    /** The database without the text of downloaded chapters. */
    val libraryDataBytes: Long get() = files.databaseBytes - downloadedTextBytes
}

/**
 * Measures and clears the app's on-device storage for the Data management screen.
 * [usedBytes] is cheap enough for a menu, [measure] is not; the clear paths are the
 * safe, reversible ones (cover cache re-downloads, browse rows re-fetch on open).
 */
@Singleton
class StorageManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val novelDao: NovelDao,
    private val chapterDao: ChapterDao,
    private val chapterImageStore: ChapterImageStore,
    private val bookFileStore: BookFileStore,
    private val removedBooks: RemovedBookFiles,
    private val transientNovelPruner: TransientNovelPruner,
    private val privateExtensionStore: PrivateExtensionStore,
) {

    private val _lastUsedBytes = MutableStateFlow<Long?>(null)

    /** The newest total that was measured, by any screen. Null until the first one. */
    val lastUsedBytes: StateFlow<Long?> = _lastUsedBytes.asStateFlow()

    /** Everything the Storage page shows. Slow with many downloads, because it goes through their text. */
    suspend fun measure(): StorageBreakdown = withContext(Dispatchers.IO) {
        val removed = removedBooks.measure()
        val chapterStats = chapterDao.getStorageChapterStats()
        val images = chapterImageStore.usage()
        val installers = installerApks()
        val files = files(images, installers)
        val device = StatFs(context.dataDir.path)
        StorageBreakdown(
            files = files,
            removed = removed,
            libraryNovels = novelDao.countFavorites(),
            libraryChapters = chapterStats.libraryChapters,
            browseNovels = novelDao.countClearableBrowse(),
            downloadedTextCount = chapterStats.downloadedTextCount,
            downloadedTextLength = chapterStats.downloadedTextBytes,
            downloadedImageCount = images.fileCount,
            installerCount = installers.size,
            deviceFreeBytes = device.availableBytes,
            deviceTotalBytes = device.totalBytes,
        ).also { _lastUsedBytes.value = files.usedBytes }
    }

    /** The same total as [measure], from the sizes of the files alone. Also updates [lastUsedBytes]. */
    suspend fun usedBytes(): Long = withContext(Dispatchers.IO) {
        files(chapterImageStore.usage(), installerApks()).usedBytes.also { _lastUsedBytes.value = it }
    }

    private fun files(images: ImageStoreUsage, installers: List<File>) = StorageFiles(
        chapterImageBytes = images.bytes,
        bookFileBytes = bookFileStore.usage() + File(context.filesDir, "epub_covers").listFiles().orEmpty().sumOf { it.length() },
        coverCacheBytes = context.imageLoader.diskCache?.size ?: 0L,
        databaseBytes = databaseBytes(),
        installerBytes = installers.sumOf { it.length() },
        privateExtensionsBytes = privateExtensionStore.usageBytes(),
    )

    suspend fun clearRemovedBooks(confirmed: RemovedFiles) = withContext(Dispatchers.IO) {
        removedBooks.clear(confirmed)
    }

    /** Drop the Coil cover cache (disk + memory). Covers re-download on next view. */
    suspend fun clearCoverCache() = withContext(Dispatchers.IO) {
        context.imageLoader.apply {
            diskCache?.clear()
            memoryCache?.clear()
        }
    }

    /** Force-remove eligible browse rows now; returns how many novels were dropped. */
    suspend fun clearBrowseData(): Int = transientNovelPruner.clearAll()

    /** Delete leftover installer APKs; returns how many files were removed. */
    suspend fun clearInstallerFiles(): Int = withContext(Dispatchers.IO) {
        installerApks().count { it.delete() }
    }

    /** Include older versions' cached installers as well as the current update directory. */
    private fun installerApks(): List<File> =
        listOf(context.cacheDir, File(context.cacheDir, "updates")).flatMap { dir ->
            dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }.orEmpty().toList()
        }

    /** grimoire.db plus its write-ahead log and shared-memory sidecar files. */
    private fun databaseBytes(): Long {
        val db = context.getDatabasePath("grimoire.db")
        return listOf(db, File("${db.path}-wal"), File("${db.path}-shm"))
            .filter { it.isFile }
            .sumOf { it.length() }
    }
}
