package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.grimoire.app.data.local.entity.SourceChapterEntity

@Dao
interface SourceChapterDao {
    @Query("SELECT k.* FROM source_chapter_identities k JOIN chapters c ON c.id = k.chapterId WHERE c.novelId = :novelId")
    suspend fun ofNovel(novelId: Long): List<SourceChapterEntity>

    @Upsert
    suspend fun put(chapters: List<SourceChapterEntity>)
}
