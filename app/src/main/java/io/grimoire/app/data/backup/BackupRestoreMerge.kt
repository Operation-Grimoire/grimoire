package io.grimoire.app.data.backup

import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity

/** A backup has no local image bytes or permission to read another device's files. */
internal fun portableCover(value: String?): String? =
    value?.takeUnless { it.startsWith("file:", true) || it.startsWith("content:", true) }

internal fun mergeBackupNovel(novel: BackupNovel, existing: NovelEntity?, categoryId: Long?): NovelEntity? {
    // App backups carry local-book reading state, not the imported book text.
    if (novel.sourceId == LOCAL_SOURCE_ID && existing == null) return null
    // Unread chapters, including the ending, can be absent from the backup.
    val awaitingEnding = novel.sourceId != LOCAL_SOURCE_ID && novel.status == NovelStatus.COMPLETED.ordinal
    return NovelEntity(
        id = existing?.id ?: 0,
        sourceId = novel.sourceId,
        url = novel.url,
        title = novel.title,
        thumbnailUrl = portableCover(novel.thumbnailUrl) ?: existing?.thumbnailUrl,
        author = novel.author ?: existing?.author,
        description = novel.description ?: existing?.description,
        genres = if (novel.genres.isNotEmpty()) novel.genres else (existing?.genres ?: ""),
        status = if (awaitingEnding) existing?.status ?: NovelStatus.UNKNOWN.ordinal else novel.status,
        favorite = novel.favorite || (existing?.favorite ?: false),
        lastUpdated = if (awaitingEnding) existing?.lastUpdated ?: 0L else maxOf(novel.lastUpdated, existing?.lastUpdated ?: 0L),
        chapterSortOrder = novel.chapterSortOrder,
        categoryId = categoryId ?: existing?.categoryId,
        lastReadAt = maxOf(novel.lastReadAt, existing?.lastReadAt ?: 0L),
        rating = novel.rating ?: existing?.rating,
        ratingCount = novel.ratingCount ?: existing?.ratingCount,
        userRating = novel.userRating ?: existing?.userRating,
        notifyOnNewChapters = novel.notifyOnNewChapters || (existing?.notifyOnNewChapters ?: false),
        notifyOnNewLockedChapters = novel.notifyOnNewLockedChapters || (existing?.notifyOnNewLockedChapters ?: false),
        autoDownloadNewChapters = novel.autoDownloadNewChapters || (existing?.autoDownloadNewChapters ?: false),
        language = novel.language ?: existing?.language,
        readerTextAlign = if (novel.readerTextAlign != 0) novel.readerTextAlign
            else (existing?.readerTextAlign ?: 0),
        // Never in the backup (device-local file) — keep whatever this device has.
        customCoverPath = existing?.customCoverPath,
        customCoverUrl = portableCover(novel.customCoverUrl) ?: existing?.customCoverUrl,
        overrideTitle = novel.overrideTitle ?: existing?.overrideTitle,
        overrideAuthor = novel.overrideAuthor ?: existing?.overrideAuthor,
        overrideDescription = novel.overrideDescription ?: existing?.overrideDescription,
        overrideStatus = novel.overrideStatus ?: existing?.overrideStatus,
        overrideGenres = novel.overrideGenres ?: existing?.overrideGenres,
    )
}

internal val BackupChapter.isPrivate: Boolean get() = privateMark > 0 || privatePlace

/** The chapter as everybody may know it: before what was done in Incognito. [isHere]: this device has it already. */
internal fun BackupChapter.withoutPrivate(isHere: Boolean): BackupChapter = if (!isPrivate) this else copy(
    // A mark that is private is the opposite of the one before it, unless it was undone in Incognito again.
    read = when (privateMark) {
        0 -> read
        1 -> !read && !isHere
        else -> false
    },
    firstReadAt = firstReadAt.takeIf { privateMark < 2 },
    readProgress = if (privatePlace) 0f else readProgress,
    readAnchorItemIndex = readAnchorItemIndex.takeIf { !privatePlace },
    readAnchorItemOffset = readAnchorItemOffset.takeIf { !privatePlace },
)

/** The private part of [c] on top of its [row], which has all the rest. To be written as if in Incognito. */
internal fun mergePrivate(c: BackupChapter, row: ChapterEntity, isNew: Boolean): ChapterEntity {
    val merged = mergeBackupChapter(c, row, row.novelId)
    val read = if (isNew) c.read else merged.read
    // A chapter that was marked unread again has nothing that would keep its time private.
    return merged.copy(read = read, firstReadAt = row.firstReadAt ?: c.firstReadAt.takeIf { read })
}

internal fun mergeBackupChapter(c: BackupChapter, existingCh: ChapterEntity?, novelId: Long): ChapterEntity {
    val backupHasAnchor = c.readAnchorItemIndex != null && c.readAnchorItemOffset != null &&
        (c.readAnchorItemIndex != 0 || c.readAnchorItemOffset != 0)
    val localHasAnchor = existingCh != null &&
        (existingCh.readAnchorItemIndex != 0 || existingCh.readAnchorItemOffset != 0)
    val useBackupAnchor = backupHasAnchor && (existingCh == null ||
        c.readProgress > existingCh.readProgress ||
        (!localHasAnchor && c.readProgress >= existingCh.readProgress))
    return ChapterEntity(
        id = existingCh?.id ?: 0,
        novelId = novelId,
        url = c.url,
        name = c.name,
        uploadDate = c.uploadDate,
        chapterNumber = c.chapterNumber,
        translator = c.translator ?: existingCh?.translator,
        read = c.read || (existingCh?.read ?: false),
        readProgress = maxOf(c.readProgress, existingCh?.readProgress ?: 0f),
        readAnchorItemIndex = if (useBackupAnchor) c.readAnchorItemIndex!! else existingCh?.readAnchorItemIndex ?: 0,
        readAnchorItemOffset = if (useBackupAnchor) c.readAnchorItemOffset!! else existingCh?.readAnchorItemOffset ?: 0,
        locked = existingCh?.locked ?: c.locked ?: false,
        downloadStatus = existingCh?.downloadStatus ?: 0,
        queueOrder = existingCh?.queueOrder ?: 0L,
        firstReadAt = c.firstReadAt ?: existingCh?.firstReadAt,
        wordCount = if (c.wordCount > 0) c.wordCount else (existingCh?.wordCount ?: 0),
    )
}
