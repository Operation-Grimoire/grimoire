package io.grimoire.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * The user marked a chapter read or unread [at] this time (epoch milliseconds), also where that
 * changed nothing here: another device may have marked it the other way before, and sync not
 * know of it yet. It stays on this device: not synced and not in a backup.
 */
@Entity(tableName = "read_requests", foreignKeys = [ForeignKey(
    entity = ChapterEntity::class, parentColumns = ["id"], childColumns = ["chapterId"], onDelete = ForeignKey.CASCADE,
)])
data class ReadRequestEntity(
    @PrimaryKey val chapterId: Long,
    val read: Boolean,
    val at: Long,
    /** Above 0 the mark is for this device alone and is never sent, and [at] is 0. With 2 so is the time of the first read. */
    @ColumnInfo(defaultValue = "0") val onlyHere: Int = 0,
    /** Service clock at the public tap. Null for private marks and requests from older versions. */
    val requestHlc: String? = null,
)
