package io.grimoire.app.data.backup

import androidx.room.withTransaction
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.sync.SyncIncognito

/**
 * The chapters of the novel in row [novelId] that something was read of. The reader may be in
 * Incognito right now, so what is private of them is read in the same transaction.
 */
internal suspend fun AppDatabase.backupChapters(novelId: Long): List<BackupChapter> = withTransaction {
    val private = SyncIncognito.kept(openHelper.writableDatabase, novelId)
    chapterDao().getBackupChaptersOnce(novelId).map { c ->
        BackupChapter(
            url = c.url,
            name = c.name,
            uploadDate = c.uploadDate,
            chapterNumber = c.chapterNumber,
            translator = c.translator,
            read = c.read,
            readProgress = c.readProgress,
            readAnchorItemIndex = c.readAnchorItemIndex,
            readAnchorItemOffset = c.readAnchorItemOffset,
            locked = c.locked,
            firstReadAt = c.firstReadAt,
            wordCount = c.wordCount,
            privateMark = private.marks[c.id] ?: 0,
            privatePlace = c.id in private.places,
        )
    }
}

/**
 * Puts [chapters] back into the novel in row [novelId]. The backup says what of them is private, not
 * whether Incognito is on while it is restored: first everything as everybody may know it, and then
 * what was read in Incognito on top.
 */
internal suspend fun AppDatabase.restoreChapters(novelId: Long, chapters: List<BackupChapter>) = withTransaction {
    val db = openHelper.writableDatabase
    val here = chapterDao().getChaptersOnce(novelId).associateBy { it.url }
    SyncIncognito.marking(db, private = false) {
        chapterDao().restoreChapters(chapters.map { c -> mergeBackupChapter(c.withoutPrivate(isHere = c.url in here), here[c.url], novelId) })
    }
    val private = chapters.filter { it.isPrivate }.ifEmpty { return@withTransaction }
    val rows = chapterDao().getChaptersOnce(novelId).associateBy { it.url }
    SyncIncognito.marking(db, private = true) {
        chapterDao().upsertAll(private.mapNotNull { c -> rows[c.url]?.let { row -> mergePrivate(c, row, isNew = c.url !in here).takeIf { it != row } } })
    }
    // A chapter that was unread here before the restore did not change, so no trigger saw the mark.
    private.filter { it.privateMark > 0 && !it.read && here[it.url]?.read == false }.forEach { SyncIncognito.keepUnread(db, here.getValue(it.url).id) }
}
