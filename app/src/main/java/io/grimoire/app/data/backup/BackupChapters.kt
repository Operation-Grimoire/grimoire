package io.grimoire.app.data.backup

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.sync.LibraryMirror
import io.grimoire.app.data.sync.SupportSyncSql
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
    chapterDao().restoreChapters(openHelper.writableDatabase, novelId, chapters)
}

/** Both passes and the private markers belong to the caller's restore transaction. */
internal suspend fun ChapterDao.restoreChapters(db: SupportSQLiteDatabase, novelId: Long, chapters: List<BackupChapter>) {
    val sql = SupportSyncSql(db)
    val here = getChaptersOnce(novelId).associateBy { it.url }
    val public = chapters.map { c -> mergeBackupChapter(c.withoutPrivate(isHere = c.url in here), here[c.url], novelId) }
    LibraryMirror.supersedeMarkActions(sql, public.mapNotNull { merged ->
        here[merged.url]?.takeIf { it.read != merged.read || it.firstReadAt != merged.firstReadAt }?.id
    })
    SyncIncognito.marking(db, private = false) { restoreChapters(public) }
    val private = chapters.filter { it.isPrivate }.ifEmpty { return }
    val rows = getChaptersOnce(novelId).associateBy { it.url }
    val beforePrivateChangeId = LibraryMirror.maxChangeId(sql)
    val privateUpdates = private.mapNotNull { c ->
        rows[c.url]?.let { row ->
            val merged = mergePrivate(c, row, isNew = c.url !in here)
            if (merged != row) Triple(c, row, merged) else null
        }
    }
    LibraryMirror.supersedeMarkActions(sql, privateUpdates.mapNotNull { (_, before, merged) ->
        before.id.takeIf { before.read != merged.read || before.firstReadAt != merged.firstReadAt }
    })
    SyncIncognito.marking(db, private = true) {
        upsertAll(privateUpdates.map { it.third })
    }
    // An already-read chapter can acquire only a private date. That write also
    // fires the read trigger and needs exactly the same protection as a new read.
    for ((c, before, merged) in privateUpdates) {
        val addedDate = merged.firstReadAt != null && merged.firstReadAt != before.firstReadAt
        if (c.privateMark > 0 && (merged.read != before.read || addedDate)) {
            val onlyHere = if (addedDate) LibraryMirror.ONLY_HERE_DATED else 1
            SyncIncognito.keepMark(db, before.id, merged.read, onlyHere, afterChangeId = beforePrivateChangeId)
        }
    }
    // A chapter that was unread here before the restore did not change, so no private write ran on it.
    private.filter { it.privateMark > 0 && !it.read && here[it.url]?.read == false }.forEach {
        SyncIncognito.keepUnread(db, here.getValue(it.url).id)
    }
}
