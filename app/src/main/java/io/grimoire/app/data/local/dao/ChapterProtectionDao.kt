package io.grimoire.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.grimoire.app.data.local.withoutDownload
import io.grimoire.app.data.local.entity.ChapterAddress
import io.grimoire.app.data.local.entity.ChapterHold
import io.grimoire.reading.Fact
import io.grimoire.reading.Ledger
import io.grimoire.reading.NovelKey
import io.grimoire.reading.Reason
import io.grimoire.reading.StoredChapterContent
import java.util.UUID
import io.grimoire.app.data.libraryupdate.StoredEvidence
import kotlinx.coroutines.flow.Flow

@Dao
interface ChapterProtectionDao {
    @Query("SELECT * FROM chapter_addresses WHERE sourceId=:source AND novelUrl=:novel")
    suspend fun addresses(source: Long, novel: String): List<ChapterAddress>

    @Upsert
    suspend fun putAddresses(rows: List<ChapterAddress>)

    suspend fun ledger(key: NovelKey): Ledger {
        val rows = addresses(key.sourceId, key.url)
        val book = rows.singleOrNull { it.book }
        val facts = rows.filterNot { it.book }.associate {
            it.url to Fact(it.everLocked, it.permanent?.let(Reason::valueOf), it.doubted, it.verifying)
        }
        return Ledger(facts, book?.protectedBook == true, book?.firstFiltered == true, book?.retry == true)
    }

    /** Call in the same transaction as the list change. Old addresses survive a move or removal. */
    @Transaction
    suspend fun saveChanges(key: NovelKey, before: Ledger, after: Ledger) {
        val changed = buildList {
            if (before.protectedBook != after.protectedBook || before.firstFiltered != after.firstFiltered ||
                before.retry != after.retry) {
                add(ChapterAddress(key.sourceId, key.url, true, "", protectedBook = after.protectedBook,
                    firstFiltered = after.firstFiltered, retry = after.retry))
            }
            for ((url, fact) in after.urls) {
                if (before.urls[url] == fact) continue
                add(ChapterAddress(key.sourceId, key.url, false, url, fact.everLocked, fact.permanent?.name,
                    fact.doubted, fact.verifying))
            }
        }
        if (changed.isNotEmpty()) putAddresses(changed)
    }

    @Query("""
        SELECT c.id, EXISTS(SELECT 1 FROM chapter_content WHERE chapterId=c.id) AS saved,
            (EXISTS(SELECT 1 FROM reading_checkpoints WHERE chapterId=c.id)
              OR EXISTS(SELECT 1 FROM kept_places WHERE chapterId=c.id)) AS place,
            (EXISTS(SELECT 1 FROM read_requests WHERE chapterId=c.id)
              OR EXISTS(SELECT 1 FROM reading_state_receipts WHERE chapterId=c.id)
              OR EXISTS(SELECT 1 FROM reading_history WHERE novelId=c.novelId AND chapterId=c.id)) AS marked
        FROM chapters c WHERE c.id IN (:rows)
    """)
    suspend fun evidence(rows: List<Long>): List<StoredEvidence>

    @Query("""
        SELECT * FROM chapter_holds WHERE novelId=:book AND account IS NULL
        AND kind IN ('COPY','TEXT') ORDER BY id DESC
    """)
    fun reviewCopies(book: Long): Flow<List<ChapterHold>>

    @Query("""
        SELECT * FROM chapter_holds WHERE novelId=:book AND account IS NULL
        AND kind IN ('COPY','TEXT') AND id=:id
    """)
    suspend fun copy(book: Long, id: Long): ChapterHold?

    @Query("SELECT * FROM chapter_holds WHERE novelId=:book AND kind='COPY' AND bodyId IS NOT NULL")
    suspend fun copiesWithBody(book: Long): List<ChapterHold>

    @Query("""SELECT EXISTS (SELECT 1 FROM chapters c JOIN chapter_content t ON c.id=t.chapterId
        WHERE c.novelId=:book AND c.url=:url)""")
    suspend fun hasLiveText(book: Long, url: String): Boolean

    @Query("DELETE FROM chapter_holds WHERE novelId=:book AND account IS NULL AND kind IN ('COPY','TEXT') AND (:id IS NULL OR id=:id)")
    suspend fun deleteCopies(book: Long, id: Long?)

    @Query("""
        DELETE FROM chapter_holds WHERE novelId=:book AND kind='BODY'
        AND NOT EXISTS(SELECT 1 FROM chapter_holds c WHERE c.novelId=:book AND c.bodyId=chapter_holds.id)
    """)
    suspend fun pruneBodies(book: Long)

    @Query("""
        SELECT EXISTS(SELECT 1 FROM chapter_holds WHERE novelId=:book AND url=:url AND bodyId IS NOT NULL)
    """)
    suspend fun holdsImages(book: Long, url: String): Boolean

    @Query("SELECT DISTINCT url FROM chapter_holds WHERE novelId=:book AND bodyId IS NOT NULL")
    suspend fun imageAddresses(book: Long): List<String>

    @Query("""
        SELECT a.url FROM chapter_addresses a JOIN novels n ON n.sourceId=a.sourceId AND n.url=a.novelUrl
        WHERE n.id=:novel AND a.book=0 AND (a.permanent IS NOT NULL OR a.verifying)
    """)
    fun restrictedLinks(novel: Long): Flow<List<String>>

    @Insert
    suspend fun insert(hold: ChapterHold): Long

    @Query("SELECT id FROM chapter_holds WHERE itemKey=:key")
    suspend fun find(key: String): Long?

    // Do not pull long texts through a cursor when looking for waiting edits.
    @Query("""
        SELECT id, itemKey, sourceId, novelUrl, url, novelId, chapterId, kind, reason, account,
            privateValue, payload, bodyId, contentVersion, NULL AS content
        FROM chapter_holds WHERE sourceId=:source AND novelUrl=:novel AND account IS :account
            AND content IS NULL ORDER BY id
    """)
    suspend fun items(source: Long, novel: String, account: String?): List<ChapterHold>

    // Compare and copy bytes inside SQLite. A single saved chapter can exceed a cursor window.
    @Query("""
        SELECT h.id FROM chapters c JOIN chapter_content t ON t.chapterId=c.id
        JOIN chapter_holds h ON h.novelId=c.novelId
        WHERE c.id=:row AND c.novelId=:book AND c.url=:url AND h.contentVersion=t.contentVersion
          AND h.content=t.content LIMIT 1
    """)
    suspend fun sameBody(book: Long, row: Long, url: String): Long?

    @Query("""
        INSERT INTO chapter_holds(itemKey,sourceId,novelUrl,url,novelId,chapterId,kind,reason,privateValue,
            payload,contentVersion,content)
        SELECT :key,n.sourceId,n.url,c.url,n.id,c.id,'BODY','SAVED',1,'',t.contentVersion,t.content
        FROM chapters c JOIN novels n ON n.id=c.novelId JOIN chapter_content t ON t.chapterId=c.id
        WHERE c.id=:row AND c.novelId=:book AND c.url=:url
    """)
    suspend fun copyBody(book: Long, row: Long, url: String, key: String)

    /** A stale target or missing text aborts the caller's transaction. */
    @Transaction
    suspend fun keepBody(book: Long, row: Long, url: String): Long {
        sameBody(book, row, url)?.let { return it }
        val key = "body:" + UUID.randomUUID()
        copyBody(book, row, url, key)
        return checkNotNull(find(key))
    }

    @Query("SELECT CAST(contentVersion AS TEXT) FROM chapter_holds WHERE id=:body AND novelId=:novel")
    suspend fun bodyVersion(novel: Long, body: Long): String?

    @Query("SELECT LENGTH(CAST(content AS BLOB)) FROM chapter_holds WHERE id=:body AND novelId=:novel")
    suspend fun bodyLength(novel: Long, body: Long): Long?

    @Transaction
    suspend fun readBody(novel: Long, body: Long): StoredChapterContent? {
        val token = bodyVersion(novel, body) ?: return null
        val length = bodyLength(novel, body) ?: return null
        val text = readChapterContentInChunks(length) { offset, size -> bodyChunk(novel, body, offset, size) }
        return StoredChapterContent(checkNotNull(text), token.toInt())
    }

    @Query("SELECT substr(CAST(content AS BLOB), :offset, :size) FROM chapter_holds WHERE id=:body AND novelId=:novel")
    suspend fun bodyChunk(novel: Long, body: Long, offset: Long, size: Int): ByteArray?

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(content AS BLOB))), 0) FROM chapter_holds WHERE novelId=:novel")
    suspend fun bodyBytes(novel: Long): Long

    @Query("DELETE FROM chapter_holds WHERE id=:id")
    suspend fun remove(id: Long)

    @Query("DELETE FROM chapter_holds WHERE account=:account")
    suspend fun clearAccount(account: String)

    @Query("DELETE FROM chapter_holds WHERE novelId=:novel AND account IS NULL")
    suspend fun clearBook(novel: Long)

    @Query("UPDATE chapter_holds SET bodyId=NULL WHERE novelId=:novel AND bodyId IS NOT NULL")
    suspend fun detachBodies(novel: Long)

    @Query("DELETE FROM chapter_holds WHERE novelId=:novel AND content IS NOT NULL")
    suspend fun deleteBodies(novel: Long)

    @Query("DELETE FROM chapter_holds WHERE novelId=:novel AND account IS NULL AND kind='TEXT'")
    suspend fun deleteTextOnly(novel: Long)

    @Query("UPDATE chapter_holds SET payload=:payload WHERE id=:id AND kind='COPY'")
    suspend fun updateCopy(id: Long, payload: String)

    @Transaction
    suspend fun deleteDownloads(novel: Long) {
        for (hold in copiesWithBody(novel)) {
            updateCopy(hold.id, hold.withoutDownload())
        }
        deleteTextOnly(novel)
        detachBodies(novel)
        deleteBodies(novel)
    }
}
