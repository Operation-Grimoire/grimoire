package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.grimoire.app.data.local.entity.SourceChapterEntity

@Dao
interface SourceChapterDao {
    @Query("SELECT k.* FROM source_chapter_identities k JOIN chapters c ON c.id = k.chapterId WHERE c.novelId = :novelId")
    suspend fun ofNovel(novelId: Long): List<SourceChapterEntity>

    /** Books of a source whose file is recorded here, and whose chapters still have the numbers of an earlier version. */
    @Query("SELECT novelId FROM novel_files WHERE novelId NOT IN (SELECT novelId FROM epub_numbers)")
    suspend fun numberedBooks(): List<Long>

    /** What the old chapter numbers of the book mean, as `EpubNumbers` reads it. */
    @Query("SELECT numbers FROM epub_numbers WHERE novelId = :novelId")
    suspend fun numbers(novelId: Long): String?

    @Query("SELECT EXISTS(SELECT 1 FROM epub_numbers WHERE novelId = :novelId)")
    suspend fun hasLastingAddresses(novelId: Long): Boolean

    @Upsert
    suspend fun put(chapters: List<SourceChapterEntity>)
}
