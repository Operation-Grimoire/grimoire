package io.grimoire.app.data.local

import io.grimoire.app.data.local.entity.ReadingStateEntity
import io.grimoire.app.data.local.entity.ReadingStateReceiptEntity
import io.grimoire.app.data.local.dao.ReadingStateStorageDao
import io.grimoire.app.data.local.entity.ReadingCheckpointEntity
import io.grimoire.app.data.local.dao.ReadingCheckpointStateDao
import io.grimoire.app.data.local.dao.ChapterProtectionDao
import io.grimoire.app.data.local.entity.ChapterAddress
import io.grimoire.app.data.local.entity.ChapterHold
import androidx.room.Database
import androidx.room.RoomDatabase
import io.grimoire.app.data.local.entity.ChapterDownloadStateEntity
import io.grimoire.app.data.local.dao.ChapterDownloadStateDao
import io.grimoire.app.data.local.dao.BrowsingHistoryDao
import io.grimoire.app.data.local.dao.CategoryDao
import io.grimoire.app.data.local.dao.ChapterDao
import io.grimoire.app.data.local.dao.LibraryUpdateDao
import io.grimoire.app.data.local.dao.NovelDao
import io.grimoire.app.data.local.dao.NuBookmarkDao
import io.grimoire.app.data.local.dao.ReadingHistoryDao
import io.grimoire.app.data.local.dao.ReadingPlaceDao
import io.grimoire.app.data.local.dao.RepoDao
import io.grimoire.app.data.local.dao.SourceChapterDao
import io.grimoire.app.data.local.dao.UpdateIssueDao
import io.grimoire.app.data.local.entity.BrowsingHistoryEntity
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterContentEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.KeptPlaceEntity
import io.grimoire.app.data.local.entity.LibraryUpdateEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.NovelFileEntity
import io.grimoire.app.data.local.entity.NuBookmarkEntity
import io.grimoire.app.data.local.entity.ReadRequestEntity
import io.grimoire.app.data.local.entity.ReadingHistoryEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.local.entity.EpubNumbersEntity
import io.grimoire.app.data.local.entity.NumberedMarkEntity
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.local.entity.UpdateIssueEntity

@Database(
    entities = [
        ChapterAddress::class,
        ChapterHold::class,
        ReadingStateEntity::class,
        ReadingStateReceiptEntity::class,
        ReadingCheckpointEntity::class,
        NovelEntity::class,
        NovelFileEntity::class,
        SourceChapterEntity::class,
        EpubNumbersEntity::class,
        NumberedMarkEntity::class,
        ChapterEntity::class,
        ChapterContentEntity::class,
        ChapterDownloadStateEntity::class,
        RepoEntity::class,
        CategoryEntity::class,
        LibraryUpdateEntity::class,
        UpdateIssueEntity::class,
        NuBookmarkEntity::class,
        ReadingHistoryEntity::class,
        BrowsingHistoryEntity::class,
        KeptPlaceEntity::class,
        ReadRequestEntity::class,
    ],
    // 37 adds the sync tables, which are not entities: see LibrarySyncSchema. 39 adds the hidden-categories lock to them,
    // 40 the Book Locker files of imported books, 43 upgrades the sync tables for whole-list marks and extension sync.
    // 44 adds the original files of source EPUBs and what their chapters are known by.
    // 46 adds what the old chapter numbers of source EPUBs mean.
    // Every version from 40 on has its schema in app/schemas.
    version = 46,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun chapterProtectionDao(): ChapterProtectionDao
    abstract fun readingStateStorageDao(): ReadingStateStorageDao
    abstract fun readingCheckpointStateDao(): ReadingCheckpointStateDao
    abstract fun novelDao(): NovelDao
    abstract fun chapterDownloadStateDao(): ChapterDownloadStateDao
    abstract fun chapterDao(): ChapterDao
    abstract fun repoDao(): RepoDao
    abstract fun categoryDao(): CategoryDao
    abstract fun libraryUpdateDao(): LibraryUpdateDao
    abstract fun updateIssueDao(): UpdateIssueDao
    abstract fun nuBookmarkDao(): NuBookmarkDao
    abstract fun readingHistoryDao(): ReadingHistoryDao
    abstract fun browsingHistoryDao(): BrowsingHistoryDao
    abstract fun readingPlaceDao(): ReadingPlaceDao
    abstract fun sourceChapterDao(): SourceChapterDao
}
