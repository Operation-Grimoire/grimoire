package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import io.grimoire.app.data.local.entity.ChapterDownloadStateEntity

data class WebImageRevision(val id: Long, val url: String, val cacheRevision: String)

@Dao
interface ChapterDownloadStateDao {
    @Query("SELECT * FROM chapter_download_state WHERE chapterId = :id")
    suspend fun find(id: Long): ChapterDownloadStateEntity?

    @Query("""
        SELECT c.id, c.url, s.cacheRevision FROM chapters c
        JOIN chapter_download_state s ON s.chapterId = c.id
        JOIN chapter_content body ON body.chapterId = c.id
        WHERE c.novelId = :novelId AND s.cacheRevision IS NOT NULL
          AND c.downloadStatus IN (3, 5, 6, 7)
          AND c.url IN (SELECT url FROM chapters WHERE novelId = :novelId GROUP BY url HAVING COUNT(*) = 1)
    """)
    suspend fun webImages(novelId: Long): List<WebImageRevision>

    @Upsert suspend fun put(state: ChapterDownloadStateEntity)
}
