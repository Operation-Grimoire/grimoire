package io.grimoire.app.data.local.dao

private const val CHAPTERS_AT_ADDRESS = """
    SELECT c.* FROM chapters c
    INNER JOIN novels n ON n.id = c.novelId
    WHERE n.sourceId = :sourceId AND n.url = :novelUrl AND c.url = :chapterUrl
"""

internal const val CHAPTER_BY_NOVEL_URL_QUERY = CHAPTERS_AT_ADDRESS + " LIMIT 1"
internal const val DOWNLOAD_AT_ADDRESS_QUERY = CHAPTERS_AT_ADDRESS + " LIMIT 2"
internal const val ACTIVE_DOWNLOAD_AT_ADDRESS_QUERY = CHAPTERS_AT_ADDRESS +
    " AND c.id = (SELECT chapterId FROM chapter_download_state WHERE activeAttemptId = :attemptId)"

/**
 * Chapter lookup by stored novel identity. The row id alone scopes the chapter: novel
 * ids are AUTOINCREMENT and never reused, so the novel's URL is deliberately not
 * re-checked here. Callers' novel URLs can drift from the stored key (sources return
 * a canonicalised/absolute URL from getNovelDetails), and matching on it made the
 * reader fail with "Chapter not found in database".
 */
internal const val CHAPTER_BY_NOVEL_ID_QUERY = """
    SELECT * FROM chapters WHERE novelId = :novelId AND url = :url
    LIMIT 1
"""
