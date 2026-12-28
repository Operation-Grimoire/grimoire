package io.grimoire.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * What a chapter of a source EPUB is known by, also once its text is gone. The address of such a chapter is only
 * its position in the file, so another edition can have another chapter there.
 */
@Entity(
    tableName = "source_chapter_identities",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class, parentColumns = ["id"], childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class SourceChapterEntity(
    @PrimaryKey val chapterId: Long,
    /** SHA-256 of the letters and digits of the text. Empty when they say nothing, or were never noted. */
    val text: String,
    /** The same of the hashes of its pictures. */
    val pictures: String,
    /** Every title the file gives the chapter, one on each line. */
    val titles: String,
    /** False while the file here has no such chapter. The row keeps its mark and place, and no list shows it. */
    val listed: Boolean,
    /**
     * Stamps, one on each line, of what sync held at this address when it was the address of another chapter.
     * Two chapters can have the same title, such as "Chapter 1". And a line once this chapter was sent again, and one
     * for when the reader last did something to it.
     */
    val others: String = "",
)
