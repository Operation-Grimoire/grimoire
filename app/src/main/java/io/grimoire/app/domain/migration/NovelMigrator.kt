package io.grimoire.app.domain.migration

import androidx.room.withTransaction
import io.grimoire.app.data.cover.CustomCoverStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.sync.SyncIncognito
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.ReadingStateEntity
import io.grimoire.app.data.local.entity.ReadingStateReceiptEntity
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.state.ReadStatus
import io.grimoire.reading.state.ReadingCompletionState
import io.grimoire.reading.storage.ReadingStateReceipt
import io.grimoire.reading.storage.ReadingStateRecord
import io.grimoire.reading.storage.encodeReadingStateReceipt
import io.grimoire.reading.storage.encodeReadingStateRecord
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject

/** Progress of an in-flight or completed migration. */
sealed interface MigrationState {
    data object Idle : MigrationState
    data object Running : MigrationState
    data object Success : MigrationState
    data class Error(val message: String) : MigrationState
}

/**
 * Moves a user's read progress from one library novel onto another — typically
 * the same novel on a different source.
 *
 * Both novels and their chapters are already persisted before a migration runs,
 * so this only updates existing rows (never inserts), sidestepping the foreign
 * key pitfalls of relying on an `@Upsert` row id.
 *
 * Chapters are paired by unique normalized names first, then by unambiguous
 * chapter numbers, so repeated per-volume numbers cannot leak read state.
 */
class NovelMigrator @Inject constructor(
    private val novelDao: NovelDao,
    private val chapterDao: ChapterDao,
    private val database: AppDatabase,
    private val coverStore: CustomCoverStore,
    private val auth: io.grimoire.app.domain.auth.HiddenCategoriesAuthManager,
) {

    /**
     * Returns [toNovelId]'s chapters that would be marked read by migrating
     * [fromNovelId] onto it, with the migrated read fields already applied.
     * Used to preview the outcome before committing.
     */
    suspend fun matchReadProgress(fromNovelId: Long, toNovelId: Long): List<ChapterEntity> {
        val source = chapterDao.getChaptersOnce(fromNovelId)
        val target = chapterDao.getChapterMetadataOnce(toNovelId)
        return matchMigratedChapters(source, target, chapterDao.oldPlaceIds(fromNovelId).toSet())
    }

    /**
     * Copies read progress from [fromNovelId] onto [toNovelId], saves the target
     * to the library, and removes the original from it (its history is kept).
     */
    suspend fun migrate(fromNovelId: Long, toNovelId: Long) {
        var copiedCover: File? = null
        var previousCoverPath: String? = null
        try {
            database.withTransaction {
                val original = novelDao.catalogBook(fromNovelId) ?: error("Original novel not found")
                val destination = novelDao.catalogBook(toNovelId) ?: error("Target novel not found")
                check(auth.isUnlocked.value || (!original.hidden && !destination.hidden))
                val source = original.novel
                val target = destination.novel
                if (source.id == target.id) error("Cannot migrate a novel onto itself")

                previousCoverPath = target.customCoverPath
                source.customCoverPath?.let { path ->
                    // Finish staging so cancellation cleanup always knows the new file.
                    withContext(NonCancellable) {
                        copiedCover = coverStore.copyForMigration(target.id, path)
                    }
                }
                val targetChapters = chapterDao.getChapterMetadataOnce(toNovelId)
                val targetHadFirstRead = targetChapters.filter { it.firstReadAt != null }.mapTo(HashSet()) { it.id }
                val migrated = migratedChapters(
                    chapterDao.getChaptersOnce(fromNovelId), targetChapters, chapterDao.oldPlaceIds(fromNovelId).toSet(),
                )
                if (migrated.isNotEmpty()) {
                    chapterDao.upsertAll(migrated.map { it.chapter })
                    recordMigratedReadReceipts(
                        targetNovel = NovelKey(target.sourceId, target.url),
                        migrated = migrated,
                        targetHadFirstRead = targetHadFirstRead,
                        putState = { database.readingStateStorageDao().put(it) },
                        putReceipt = { database.readingStateStorageDao().putReceipt(it) },
                    )
                }
                for (chapter in migrated) SyncIncognito.follow(database.openHelper.writableDatabase, chapter.from, chapter.chapter.id)
                novelDao.upsert(target.withMigratedMetadata(source, copiedCover?.absolutePath))
                // Keep the original's history while moving its library membership.
                novelDao.upsert(source.copy(favorite = false))
            }
        } finally {
            if (previousCoverPath != null || copiedCover != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    // The persisted path distinguishes commit from rollback, even after cancellation.
                    runCatching {
                        coverStore.cleanupAfterMigration(
                            toNovelId, previousCoverPath, copiedCover?.absolutePath,
                            novelDao.getById(toNovelId)?.customCoverPath,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Records a local reading-state receipt for each migrated chapter whose [ChapterEntity.firstReadAt]
 * came from the source novel, so weekly statistics do not treat the migrated copy as a chapter
 * newly finished on another device (preventing double counting and Incognito leakage through moves).
 */
internal suspend fun recordMigratedReadReceipts(
    targetNovel: NovelKey,
    migrated: List<MigratedChapter>,
    targetHadFirstRead: Set<Long>,
    putState: suspend (ReadingStateEntity) -> Unit,
    putReceipt: suspend (ReadingStateReceiptEntity) -> Unit,
) {
    for (entry in migrated) {
        val ch = entry.chapter
        if (ch.firstReadAt == null || ch.id in targetHadFirstRead) continue
        val key = ChapterKey(targetNovel, ch.url.ifBlank { "legacy-blank-chapter:${ch.id}" })
        val state = ReadingCompletionState(key, if (ch.read) ReadStatus.READ else ReadStatus.UNREAD, ch.firstReadAt)
        val incarnation = UUID.randomUUID().toString()
        val commandId = "migrated:${entry.from}->${ch.id}"
        val fingerprint = migratedReceiptFingerprint(targetNovel, key.url, ch.id)
        putState(ReadingStateEntity(ch.id, encodeReadingStateRecord(ReadingStateRecord(incarnation, 0, state))))
        putReceipt(
            ReadingStateReceiptEntity(
                ch.id,
                commandId,
                encodeReadingStateReceipt(ReadingStateReceipt(commandId, incarnation, fingerprint, state, 0)),
            ),
        )
    }
}

private fun migratedReceiptFingerprint(targetNovel: NovelKey, chapterUrl: String, chapterId: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("migrated:${targetNovel.sourceId}:${targetNovel.url}:$chapterUrl:$chapterId".toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
