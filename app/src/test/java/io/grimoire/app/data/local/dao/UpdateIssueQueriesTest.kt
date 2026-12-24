package io.grimoire.app.data.local.dao

import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.app.data.sync.LibraryDatabase
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateIssueQueriesTest {
    private val db = LibraryDatabase()

    private fun novel(
        id: Long, favorite: Boolean = true, status: NovelStatus = NovelStatus.ONGOING, overrideStatus: NovelStatus? = null,
        category: Long? = null, dismissed: Boolean = false,
    ) {
        db.sql.execute(
            "INSERT INTO novels (id, sourceId, url, title, genres, status, overrideStatus, categoryId, favorite, lastUpdated, " +
                "chapterSortOrder, lastReadAt, lastAccessedAt, readerTextAlign, notifyOnNewChapters, notifyOnNewLockedChapters, " +
                "autoDownloadNewChapters) VALUES (?, ?, ?, 'Novel', '', ?, ?, ?, ?, 0, 0, 0, 0, 0, 0, 0, 0)",
            listOf(
                id, id + 100, "/n/$id", status.ordinal.toLong(), overrideStatus?.ordinal?.toLong(), category,
                if (favorite) 1L else 0L,
            ),
        )
        db.sql.execute(
            "INSERT INTO update_issues (novelId, sourcePackage, novelUrl, novelTitle, severity, message, occurredAt, failures, dismissed) " +
                "VALUES (?, '', ?, 'Novel', 1, 'x', ?, 1, ?)",
            listOf(id, "/n/$id", -id, if (dismissed) 1L else 0L),
        )
    }

    private fun listed(excludeHidden: Boolean = true): List<Long> {
        fun ids(query: String) = db.sql.query(query.replace(":excludeHidden", if (excludeHidden) "1" else "0")) { it.long(1) }
        return ids(OPEN_ISSUES_QUERY.replace("ui.*", "ui.id, ui.novelId")).also {
            assertEquals(it, ids(OPEN_ISSUES_WITH_SOURCE_QUERY.replace("ui.*, n.sourceId", "ui.id, ui.novelId, n.sourceId")))
        }.map { it!! }
    }

    private fun stored(): List<Long> = db.sql.query("SELECT novelId FROM update_issues ORDER BY novelId") { it.long(0)!! }

    @Test fun `removed and completed novels have no problems`() {
        novel(1)
        novel(2, favorite = false)
        novel(3, status = NovelStatus.COMPLETED)
        novel(4, overrideStatus = NovelStatus.COMPLETED)
        novel(5, status = NovelStatus.COMPLETED, overrideStatus = NovelStatus.ONGOING)
        assertEquals(listOf(1L, 5L), listed())

        db.sql.execute(CLEAR_ISSUES_OF_NOVELS_NOT_UPDATED_QUERY)
        assertEquals(listOf(1L, 5L), stored())
    }

    @Test fun `only the Completed status ends the updates of a novel`() {
        for (status in NovelStatus.entries) novel(status.ordinal + 1L, status = status)
        val updated = NovelStatus.entries.filter { it != NovelStatus.COMPLETED }.map { it.ordinal + 1L }
        assertEquals(updated, listed())
    }

    @Test fun `a dismissed problem is not listed but remembered`() {
        novel(1)
        novel(2, dismissed = true)
        assertEquals(listOf(1L), listed())
        db.sql.execute(CLEAR_ISSUES_OF_NOVELS_NOT_UPDATED_QUERY)
        assertEquals(listOf(1L, 2L), stored())
    }

    @Test fun `hidden categories are left out while they are locked`() {
        db.sql.execute("INSERT INTO categories (id, name, `order`, isDefault, isHidden) VALUES (5, 'Hidden', 0, 0, 1), (6, 'Shown', 1, 0, 0)")
        novel(1, category = 5)
        novel(2, category = 6)
        novel(3)
        assertEquals(listOf(2L, 3L), listed())
        assertEquals(listOf(1L, 2L, 3L), listed(excludeHidden = false))
    }
}
