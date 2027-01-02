package io.grimoire.app.data.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.library.withKnownCategories
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.app.data.local.InstalledSourceIdentity
import io.grimoire.app.data.local.SOURCE_ID_MIGRATION_KEY
import io.grimoire.app.data.local.SourceIdMigrator
import io.grimoire.app.data.local.restoreSourceIds
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.NuBookmarkDao
import io.grimoire.app.data.local.dao.RepoDao
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.NuBookmarkEntity
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.SyncSql
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import javax.inject.Singleton

sealed class BackupResult {
    data class Success(
        val fileName: String,
        val fileUri: String,
        val novelCount: Int,
        val omitted: Int = 0,
        val keptComplete: Boolean = false,
        val hasReview: Boolean = false,
    ) : BackupResult()
    data class Confirm(val omitted: Int) : BackupResult()
    data class Failure(val error: BackupError, val retryable: Boolean = true) : BackupResult()
}

/** Held only for the lifetime of the restore result. No library rows or URI grant are needed to retry. */
class PendingBackupSettings internal constructor(internal val preferences: List<BackupPreference>)

sealed class RestoreResult {
    data class Success(
        val novelCount: Int,
        val chapterCount: Int,
        val pendingSettings: PendingBackupSettings? = null,
        val reviewed: Int = 0,
    ) : RestoreResult()
    data class Failure(val error: BackupError) : RestoreResult()
}

@OptIn(ExperimentalSerializationApi::class)
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val novelDao: NovelDao,
    private val categoryDao: CategoryDao,
    private val repoDao: RepoDao,
    private val nuBookmarkDao: NuBookmarkDao,
    private val dataStore: DataStore<Preferences>,
    private val database: AppDatabase,
    private val sourceIdMigrator: SourceIdMigrator,
    private val importer: BookImporter,
) {

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val backupMutex = Mutex()

    suspend fun backupTo(folderUri: Uri, automatic: Boolean = false, confirmed: Int = 0): BackupResult = withContext(Dispatchers.IO) {
        backupMutex.withLock {
            try {
                createBackup(folderUri, automatic, confirmed)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                backupFailure(e)
            }
        }
    }

    private suspend fun createBackup(folderUri: Uri, automatic: Boolean, confirmed: Int): BackupResult {
        val folder = DocumentFile.fromTreeUri(context, folderUri)
            ?: return BackupResult.Failure(BackupError.FOLDER_UNAVAILABLE, retryable = false)
        if (!folder.exists() || !folder.canWrite()) {
            return BackupResult.Failure(BackupError.FOLDER_UNAVAILABLE, retryable = false)
        }
        // Finish the snapshot privately before naming a file or asking for consent.
        val staged = java.io.File(context.cacheDir, "backup-in-progress.gz")
        try {
            val novels = novelDao.getForBackup()
            val categories = categoryDao.getAllOnce()
            val categoryById = categories.associateBy { it.id }
            val repos = repoDao.getAllOnce()
            val nuBookmarks = nuBookmarkDao.getAll().first()
            val preferences = dataStore.dumpPreferences()
            val info = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }.getOrNull()
            val appVersionCode = info?.let {
                @Suppress("DEPRECATION")
                it.versionCode
            } ?: 0
            val appVersionName = info?.versionName.orEmpty()

            var omitted = 0
            var hasReview = false
            GZIPOutputStream(BufferedOutputStream(staged.outputStream())).use { gz ->
                writeBackupStream(
                    out = gz,
                    novels = novels,
                    categories = categories,
                    categoryById = categoryById,
                    repos = repos,
                    nuBookmarks = nuBookmarks,
                    preferences = preferences,
                    appVersionCode = appVersionCode,
                    appVersionName = appVersionName,
                    omit = { omitted += it },
                    review = { hasReview = true },
                )
            }
            if (confirmOmissions(automatic, confirmed, omitted)) return BackupResult.Confirm(omitted)
            val fileName = backupName(generateFileName(automatic), omitted)
            val target = folder.createFile(BACKUP_MIME_TYPE, fileName)
                ?: return BackupResult.Failure(BackupError.WRITE_FAILED)
            try {
                context.contentResolver.openOutputStream(target.uri)?.use { out ->
                    staged.inputStream().use { it.copyTo(out) }
                } ?: throw IOException("No output stream for the backup file")
            } catch (e: Throwable) {
                runCatching { target.delete() }
                throw e
            }
            val keptComplete = automatic && try {
                pruneAutomaticBackups(folderUri, folder, target, incomplete = omitted > 0)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Automatic backup retention failed", e)
                false
            }
            return BackupResult.Success(target.name ?: fileName, target.uri.toString(), novels.size, omitted, keptComplete, hasReview)
        } finally {
            staged.delete()
        }
    }

    private fun backupFailure(cause: Throwable): BackupResult.Failure {
        Log.w(TAG, "Backup failed", cause)
        return BackupResult.Failure(
            BackupError.ofBackup(cause),
            retryable = cause !is SecurityException && cause !is IllegalArgumentException,
        )
    }

    /** Whether [folderUri] still exists and this app may still write to it. */
    suspend fun canWriteTo(folderUri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            DocumentFile.fromTreeUri(context, folderUri)?.let { it.exists() && it.canWrite() } ?: false
        }.getOrDefault(false)
    }

    /** Keep separate ownership records, even if a provider renames a file. */
    private suspend fun pruneAutomaticBackups(
        folderUri: Uri, folder: DocumentFile, current: DocumentFile, incomplete: Boolean,
    ): Boolean {
        val completeKey = stringSetPreferencesKey(AUTOMATIC_BACKUP_REGISTRY_PREFIX + folderUri)
        val key = if (incomplete) stringSetPreferencesKey(AUTOMATIC_BACKUP_REGISTRY_PREFIX + "incomplete:" + folderUri)
            else completeKey
        val currentUri = current.uri.toString()
        // Register only after the complete gzip stream was closed successfully.
        val registry = dataStore.edit { it[key] = it[key].orEmpty() + currentUri }
        val files = folder.listFiles()
        val candidates = files.filter { it.isFile }.map {
            AutomaticBackupFile(it.uri.toString(), it.name.orEmpty())
        }
        val deletions = automaticBackupsToDelete(candidates, registry[key].orEmpty(), currentUri, incomplete).toSet()
        val deleted = files.filter { it.uri.toString() in deletions }
            .filter { it.delete() }.map { it.uri.toString() }.toSet()
        // A provider may return an incomplete listing; retain provenance for missing files.
        if (deleted.isNotEmpty()) dataStore.edit { it[key] = it[key].orEmpty() - deleted }
        return incomplete && hasCompleteBackup(candidates, registry[completeKey].orEmpty(), currentUri)
    }

    suspend fun restoreFrom(fileUri: Uri): RestoreResult = restoreFrom(fileUri, recovery = false)

    internal suspend fun restoreFrom(fileUri: Uri, recovery: Boolean): RestoreResult = withContext(Dispatchers.IO) {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val backup = try {
            readBackup(fileUri, digest)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Could not read the backup file", e)
            null
        } ?: return@withContext RestoreResult.Failure(BackupError.READ_FAILED)

        if (backup.version > BackupFile.CURRENT_VERSION) {
            return@withContext RestoreResult.Failure(BackupError.NEWER_VERSION)
        }
        try {
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            database.withKnownCategories { applyBackup(backup, hash, recovery) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Restore failed", e)
            RestoreResult.Failure(BackupError.RESTORE_FAILED)
        }
    }

    private fun readBackup(fileUri: Uri, digest: java.security.MessageDigest): BackupFile? =
        context.contentResolver.openInputStream(fileUri)?.use { raw ->
            val buffered = BufferedInputStream(java.security.DigestInputStream(raw, digest))
            buffered.mark(2)
            val b1 = buffered.read()
            val b2 = buffered.read()
            buffered.reset()
            val isGzip = b1 == 0x1f && b2 == 0x8b
            if (isGzip) {
                GZIPInputStream(buffered).use { json.decodeFromStream(BackupFile.serializer(), it) }
            } else {
                json.decodeFromStream(BackupFile.serializer(), buffered)
            }
        }

    private suspend fun writeBackupStream(
        out: OutputStream,
        novels: List<NovelEntity>,
        categories: List<CategoryEntity>,
        categoryById: Map<Long, CategoryEntity>,
        repos: List<RepoEntity>,
        nuBookmarks: List<NuBookmarkEntity>,
        preferences: List<BackupPreference>,
        appVersionCode: Int,
        appVersionName: String,
        omit: (Int) -> Unit,
        review: () -> Unit,
    ) {
        // Stream the JSON manually so we never hold all chapters in memory at once.
        out.writeUtf8("{")
        out.writeUtf8("\"version\":${BackupFile.CURRENT_VERSION},")
        out.writeUtf8("\"createdAt\":${System.currentTimeMillis()},")
        out.writeUtf8("\"appVersionCode\":$appVersionCode,")
        out.writeUtf8("\"appVersionName\":")
        json.encodeToStream(String.serializer(), appVersionName, out)
        out.writeUtf8(",\"categories\":")
        json.encodeToStream(
            ListSerializer(BackupCategory.serializer()),
            categories.map { BackupCategory(it.name, it.order, it.isDefault, it.isHidden, it.id) },
            out,
        )
        out.writeUtf8(",\"repos\":")
        json.encodeToStream(
            ListSerializer(BackupRepo.serializer()),
            repos.map { BackupRepo(it.name, it.indexUrl, it.enabled, it.addedAt) },
            out,
        )
        out.writeUtf8(",\"nuBookmarks\":")
        json.encodeToStream(
            ListSerializer(BackupNuBookmark.serializer()),
            nuBookmarks.map { BackupNuBookmark(it.slug, it.url, it.title, it.coverUrl, it.addedAt) },
            out,
        )
        out.writeUtf8(",\"preferences\":")
        json.encodeToStream(ListSerializer(BackupPreference.serializer()), preferences, out)
        out.writeUtf8(",\"novels\":[")
        var first = true
        for (n in novels) {
            if (!first) out.writeUtf8(",")
            first = false
            // Only chapters with restorable state — untouched ones are re-scraped on open.
            var skipped = 0
            val chapters = database.backupChapters(n.id, review) { skipped += it }
            omit(skipped)
            // Build one novel at a time and stream it, then let the GC reclaim chapters.
            val backupNovel = BackupNovel(
                sourceId = n.sourceId,
                url = n.url,
                title = n.title,
                thumbnailUrl = portableCover(n.thumbnailUrl),
                author = n.author,
                description = n.description,
                genres = n.genres,
                status = n.status,
                favorite = n.favorite,
                lastUpdated = n.lastUpdated,
                chapterSortOrder = n.chapterSortOrder,
                categoryRef = n.categoryId,
                categoryName = n.categoryId?.let { categoryById[it]?.name },
                lastReadAt = n.lastReadAt,
                rating = n.rating,
                ratingCount = n.ratingCount,
                userRating = n.userRating,
                notifyOnNewChapters = n.notifyOnNewChapters,
                notifyOnNewLockedChapters = n.notifyOnNewLockedChapters,
                autoDownloadNewChapters = n.autoDownloadNewChapters,
                language = n.language,
                readerTextAlign = n.readerTextAlign,
                customCoverUrl = portableCover(n.customCoverUrl),
                overrideTitle = n.overrideTitle,
                overrideAuthor = n.overrideAuthor,
                overrideDescription = n.overrideDescription,
                overrideStatus = n.overrideStatus,
                overrideGenres = n.overrideGenres,
                chapters = chapters,
                markedUnreadAt = if (skipped > 0 || chapters.any { it.read || it.readProgress > 0f && it.readProgress < 1f }) null
                    else RoomSyncDatabase(database).transaction { ContinueResets.times(it, n.id, n.sourceId, n.url).markedAt },
            )
            json.encodeToStream(BackupNovel.serializer(), backupNovel, out)
        }
        out.writeUtf8("]}")
    }

    /** Apply compatible backed-up preferences after the database restore succeeds. */
    private suspend fun restorePreferences(preferences: List<BackupPreference>) {
        dataStore.edit { prefs ->
            restoreBackupPreferences(prefs, preferences)
            prefs[booleanPreferencesKey(SOURCE_ID_MIGRATION_KEY)] = false
        }
    }

    internal suspend fun retryRecoverySettings(pending: PendingBackupSettings?): Boolean {
        val settings = pending ?: run {
            val backup = readBackup(Uri.fromFile(recoveryFile(context)), java.security.MessageDigest.getInstance("SHA-256"))
                ?: return false
            PendingBackupSettings(backup.preferences)
        }
        return retrySettings(settings) == null
    }

    private suspend fun applyBackup(backup: BackupFile, digest: String, recovery: Boolean): RestoreResult.Success =
        sourceIdMigrator.withRestoreSources(backup.novels.any { it.sourceId != LOCAL_SOURCE_ID }) { sources ->
            val imports = backup.novels.filter { it.sourceId == LOCAL_SOURCE_ID }.map { it.url }
            val restored = importer.restoreWithOriginals(imports) {
                val result = applyDatabaseBackup(backup, sources, digest)
                if (recovery) database.openHelper.writableDatabase.markLibraryRestored()
                result
            }
            restored.copy(pendingSettings = applySettings(PendingBackupSettings(backup.preferences)))
        }

    suspend fun retrySettings(pending: PendingBackupSettings): PendingBackupSettings? =
        sourceIdMigrator.withRestoreSources(false) { applySettings(pending) }

    private suspend fun applySettings(pending: PendingBackupSettings): PendingBackupSettings? = try {
        restorePreferences(pending.preferences)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "Library restored but settings could not be saved", failure)
        pending
    }

    private suspend fun applyDatabaseBackup(
        backup: BackupFile,
        sources: List<InstalledSourceIdentity>,
        digest: String,
    ): RestoreResult.Success {
        var novelCount = 0
        var chapterCount = 0
        var reviewed = 0
        val occurrences = mutableMapOf<String, Int>()
        val categories = categoryDao.restoreCategories(backup.categories)

        for (repo in backup.repos) {
            repoDao.saveDistinct(
                RepoEntity(
                    name = repo.name,
                    indexUrl = repo.indexUrl,
                    enabled = repo.enabled,
                    addedAt = repo.addedAt,
                ),
            )
        }

        for (bookmark in backup.nuBookmarks) {
            nuBookmarkDao.upsert(
                NuBookmarkEntity(
                    slug = bookmark.slug,
                    url = bookmark.url,
                    title = bookmark.title,
                    coverUrl = bookmark.coverUrl,
                    addedAt = bookmark.addedAt,
                )
            )
        }

        val targets = if (sources.isEmpty()) emptyMap() else restoreSourceIds(
            backup.novels.map { it.sourceId to it.url }, sources,
            novelDao.getAllKeys().mapTo(mutableSetOf()) { it.sourceId to it.url },
        )
        val importedAt = System.currentTimeMillis()
        fun key(n: BackupNovel) = (targets[n.sourceId to n.url] ?: n.sourceId) to n.url
        val repeats = backup.novels.groupBy(::key).filterValues { it.size > 1 }.mapValues { (_, books) ->
            books.asSequence().flatMap { it.chapters }.groupingBy { it.url }.eachCount().filterValues { it > 1 }.keys
        }
        val sql = SupportSyncSql(database.openHelper.writableDatabase)
        for ((index, savedNovel) in backup.novels.withIndex()) {
            val sourceId = targets[savedNovel.sourceId to savedNovel.url] ?: savedNovel.sourceId
            val novel = savedNovel.copy(sourceId = sourceId)
            val effectiveId = novelDao.restoreNovel(novel, categories, sql) ?: continue
            novelCount++
            val repeated = repeats[key(savedNovel)].orEmpty()
            val accepted = if (novel.chapters.isEmpty()) 0 else database.restoreChapters(
                effectiveId, novel.chapters, RestoreOrigin(
                    digest, index, repeated, importedAt, occurrences, NumberingApp.ofBackup(backup.appVersionName),
                    epub = sources.firstOrNull { it.id == novel.sourceId }?.epub,
                    progressKind = backup.progressKind,
                ),
            )
            chapterCount += accepted
            reviewed += novel.chapters.size - accepted
            novel.markedUnreadAt?.takeIf { accepted == novel.chapters.size && repeated.isEmpty() }?.let { at ->
                RoomSyncDatabase(database).transaction { ContinueResets.remember(it, effectiveId, at) }
            }
        }
        return RestoreResult.Success(novelCount, chapterCount, reviewed = reviewed)
    }

    private fun OutputStream.writeUtf8(s: String) = write(s.toByteArray(Charsets.UTF_8))

    private fun generateFileName(automatic: Boolean): String {
        if (automatic) {
            val ts = SimpleDateFormat("yyyy-MM-dd_HHmmss_SSS", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            return "grimoire_auto_backup_${ts}_${UUID.randomUUID()}.json.gz"
        }
        val ts = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        return "grimoire_backup_$ts.json.gz"
    }

    companion object {
        const val BACKUP_MIME_TYPE = "application/gzip"
        private const val TAG = "BackupManager"
    }
}

/** Use the resolved source ID and check privacy in the transaction that restores the book. */
internal suspend fun NovelDao.restoreNovel(novel: BackupNovel, categories: RestoredCategories, sql: SyncSql): Long? {
    val existing = getBySourceUrl(novel.sourceId, novel.url)
    if (novel.sourceId == LOCAL_SOURCE_ID && existing == null) return null
    val categoryId = categories.target(novel, existing?.categoryId, sql)
    val merged = mergeBackupNovel(novel, existing, categoryId) ?: return null
    val id = upsert(merged)
    return if (existing != null && id == -1L) existing.id else id
}

/**
 * Snapshot portable DataStore preferences, tagged by runtime value type.
 * Credential-bearing keys are excluded: a backup is plaintext JSON the
 * user may park in shared storage or a cloud drive. Older PIN records can only initialize an
 * unconfigured device. Account bindings and other device state stay here.
 */
internal suspend fun DataStore<Preferences>.dumpPreferences(): List<BackupPreference> =
    data.first().asMap().mapNotNull { (key, value) ->
        if (!shouldExportPreference(key.name)) return@mapNotNull null
        when (value) {
            is Boolean -> BackupPreference(key.name, "b", value.toString())
            is Int -> BackupPreference(key.name, "i", value.toString())
            is Long -> BackupPreference(key.name, "l", value.toString())
            is Float -> BackupPreference(key.name, "f", value.toString())
            is Double -> BackupPreference(key.name, "d", value.toString())
            is String -> BackupPreference(key.name, "s", value)
            is Set<*> -> BackupPreference(key.name, "ss", stringSet = value.map { it.toString() })
            else -> null // e.g. ByteArray — not used by app prefs, skip
        }
    }
