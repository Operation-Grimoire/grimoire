package io.grimoire.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/** The device edition, independent of the edition (if any) in the account mirror. */
@Entity(
    tableName = "novel_files",
    foreignKeys = [
        ForeignKey(
            entity = NovelEntity::class, parentColumns = ["id"], childColumns = ["novelId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class NovelFileEntity(
    @PrimaryKey val novelId: Long,
    val sha256: String,
    val size: Long,
    val format: String,
    val mediaType: String,
    val fileName: String?,
    /** Sampled at download. Later preference changes never enroll existing books. */
    val autoUpload: Boolean,
    /** Only this account may act on the pending automatic or explicit upload. */
    val uploadAccount: String?,
    /**
     * The name of the file among the originals. It is made up once and stays: the novel's address or its source
     * can change, and what is on disk must still be found, and never be taken for a file without an owner.
     */
    val storedAs: String,
)
