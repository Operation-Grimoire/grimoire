package io.grimoire.app.data.local.dao

// Resolve missing bindings only in books that need it. Never choose between siblings.
internal const val EVENT_OWNERS = """
    ), missing AS (
        SELECT DISTINCT e.novelId FROM events e LEFT JOIN chapters ch ON ch.id=e.chapterId
        WHERE ch.id IS NULL
    ), sole AS (
        SELECT MIN(ch.id) AS owner,ch.novelId,ch.url FROM chapters ch
        WHERE ch.novelId IN (SELECT novelId FROM missing)
        GROUP BY ch.novelId,ch.url HAVING COUNT(*)=1
    ), targets AS (
        SELECT e.id AS eventId,COALESCE(ch.id,s.owner) AS target FROM events e
        LEFT JOIN chapters ch ON ch.id=e.chapterId
        LEFT JOIN novels n ON n.id=e.novelId
        LEFT JOIN sole s ON ch.id IS NULL AND n.url=e.novelUrl AND s.novelId=e.novelId AND s.url=e.chapterUrl
            AND trim(s.url)!='' AND substr(ltrim(s.url),1,1)!='#'
            AND NOT EXISTS (SELECT 1 FROM chapter_addresses a WHERE a.sourceId=n.sourceId AND a.novelUrl=n.url
                AND a.book=0 AND a.url=e.chapterUrl AND (a.permanent IS NOT NULL OR a.verifying OR a.doubted))
    )
"""

internal const val UPDATE_TARGETS = """
    WITH events AS (SELECT id,novelId,novelUrl,chapterUrl,chapterId FROM library_updates $EVENT_OWNERS
"""

internal const val LOGGED_CHAPTERS_QUERY = """
    $UPDATE_TARGETS
    SELECT ch.id, ch.novelId, ch.url, ch.name, ch.uploadDate, ch.chapterNumber,
           ch.translator, ch.read, ch.readProgress, ch.readAnchorItemIndex,
           ch.readAnchorItemOffset, ch.downloadStatus, ch.queueOrder,
           ch.firstReadAt, ch.wordCount, ch.locked
    FROM chapters ch
    WHERE ch.id IN (SELECT target FROM targets) AND ch.id NOT IN ($UNLISTED_CHAPTERS)
"""
