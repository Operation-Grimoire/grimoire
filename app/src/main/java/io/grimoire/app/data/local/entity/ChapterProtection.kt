package io.grimoire.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** The book row uses an empty URL and book=true. A source can itself supply an empty link. */
@Entity(tableName = "chapter_addresses", primaryKeys = ["sourceId", "novelUrl", "book", "url"])
data class ChapterAddress(
    val sourceId: Long,
    val novelUrl: String,
    val book: Boolean,
    val url: String,
    val everLocked: Boolean = false,
    val permanent: String? = null,
    val doubted: Boolean = false,
    val verifying: Boolean = false,
    val protectedBook: Boolean = false,
    val firstFiltered: Boolean = false,
    val retry: Boolean = false,
)

/**
 * One withheld value, saved snapshot or body. Keep the original row and address even
 * after removal. The versioned payload carries the field's original stamps and flags.
 * Bodies stay in SQLite and may be shared by snapshots of the same book.
 */
@Entity(
    tableName = "chapter_holds",
    indices = [
        Index("sourceId", "novelUrl", "url"),
        Index("account", "kind"),
        Index("novelId", "bodyId"),
        Index("itemKey", unique = true),
    ],
)
data class ChapterHold(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemKey: String,
    val sourceId: Long,
    val novelUrl: String,
    val url: String,
    val novelId: Long?,
    val chapterId: Long?,
    val kind: String,
    val reason: String,
    val account: String?,
    val privateValue: Boolean,
    val payload: String,
    val bodyId: Long? = null,
    val contentVersion: Int? = null,
    val content: String? = null,
)
