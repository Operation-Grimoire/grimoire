package io.grimoire.app.data.local.dao

/** 2 is the ordinal of NovelStatus.COMPLETED: a novel marked Completed is not updated any more. */
private const val STILL_UPDATED = "(n.favorite = 1 AND IFNULL(n.overrideStatus, n.status) != 2)"

/** Problems the user can still do something about. A novel that is no longer updated has none. */
private const val OPEN_ISSUES = """
    FROM update_issues ui
    INNER JOIN novels n ON n.id = ui.novelId
    LEFT JOIN categories c ON c.id = n.categoryId
    WHERE ui.dismissed = 0 AND $STILL_UPDATED
      AND (:excludeHidden = 0 OR IFNULL(c.isHidden, 0) = 0)
    ORDER BY ui.severity DESC, ui.occurredAt DESC
"""

internal const val OPEN_ISSUES_QUERY = "SELECT ui.* $OPEN_ISSUES"

internal const val OPEN_ISSUES_WITH_SOURCE_QUERY = "SELECT ui.*, n.sourceId AS sourceId $OPEN_ISSUES"

internal const val CLEAR_ISSUES_OF_NOVELS_NOT_UPDATED_QUERY = """
    DELETE FROM update_issues WHERE novelId NOT IN (SELECT n.id FROM novels n WHERE $STILL_UPDATED)
"""
