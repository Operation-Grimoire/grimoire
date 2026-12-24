package io.grimoire.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * What the reader of a chapter is offered of another device, until they answer it: a place
 * clearly further on, or, with no [fraction], that the chapter was finished there. See
 * `PlaceRule` in reading-core. It stays on this device: not synced and not in a backup.
 */
@Entity(tableName = "kept_places", foreignKeys = [ForeignKey(
    entity = ChapterEntity::class, parentColumns = ["id"], childColumns = ["chapterId"], onDelete = ForeignKey.CASCADE,
)])
data class KeptPlaceEntity(@PrimaryKey val chapterId: Long, val fraction: Double?, val keptAt: Long)
