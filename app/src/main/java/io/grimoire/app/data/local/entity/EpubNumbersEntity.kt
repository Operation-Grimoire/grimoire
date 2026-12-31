package io.grimoire.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * What the old chapter numbers of a source EPUB mean, as `EpubNumbers.encode` writes it. A book with a row here has its
 * chapters at their lasting addresses. It outlives the file, because accounts, backups and older versions go on
 * using the numbers.
 */
@Entity(
    tableName = "epub_numbers",
    foreignKeys = [
        ForeignKey(
            entity = NovelEntity::class, parentColumns = ["id"], childColumns = ["novelId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class EpubNumbersEntity(@PrimaryKey val novelId: Long, val numbers: String)

/**
 * A chapter of a source EPUB whose mark or place came under an old number, and may have been meant for another
 * chapter. It goes when the reader does something to the chapter (the trigger `numbered_mark_answered`).
 *
 * With its book at lasting addresses, the mark stays on this device: it is neither sent nor written to a backup.
 * Before that, it only says that a backup of this app ([app] is "phone") brought it, so that it is no doubt.
 */
@Entity(
    tableName = "numbered_marks",
    foreignKeys = [
        ForeignKey(
            entity = ChapterEntity::class, parentColumns = ["id"], childColumns = ["chapterId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class NumberedMarkEntity(@PrimaryKey val chapterId: Long, val app: String?)
