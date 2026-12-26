package io.grimoire.reading.sync

enum class RecordKind { NOVEL, CATEGORY, CHAPTER_STATE, RESUME, SOURCE }

/** One synced record, by kind and sync id. */
data class RecordRef(val kind: RecordKind, val id: String)

/** Display metadata a device without the source installed can still show. */
data class NovelSnapshot(
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val sourceName: String? = null,
)

/** The user's own edits to a novel's metadata. An absent field shows the source's value. */
data class NovelOverrides(val title: String? = null, val author: String? = null)

/** [fraction] is 0 at the start of the chapter and 1 at the end. */
data class ChapterProgress(val fraction: Double, val anchor: String? = null) {
    init {
        require(fraction in 0.0..1.0) { "Progress is a fraction from 0 to 1" }
    }
}

/**
 * A record as the service holds it. The service merges every edit and returns the
 * result; a device stores that result as is and never merges by hand.
 */
sealed interface SyncRecord {
    val ref: RecordRef

    /** The record's place in the account's change sequence. */
    val seq: Long

    /** The newest stamp applied to the record. */
    val hlc: Hlc

    data class Novel(
        val novelId: String,
        val sourceId: Long,
        val novelUrl: String,
        val inLibrary: Boolean,
        val membershipRevision: Long,
        val snapshot: NovelSnapshot? = null,
        val overrides: NovelOverrides? = null,
        val categoryId: String? = null,
        val rating: Int? = null,
        override val seq: Long,
        override val hlc: Hlc,
        /** Imported books only: the file the Book Locker holds. Null when none, or it was deleted from the cloud. */
        val file: NovelFile? = null,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.NOVEL, novelId)
    }

    data class Category(
        val categoryId: String,
        val name: String,
        val order: Int,
        val hidden: Boolean,
        override val seq: Long,
        override val hlc: Hlc,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.CATEGORY, categoryId)
    }

    data class ChapterState(
        val chapterId: String,
        val novelId: String,
        val chapterUrl: String,
        val read: Boolean,
        /** Epoch milliseconds of the earliest first read. Sync never clears it. */
        val firstReadAt: Long? = null,
        val progress: ChapterProgress? = null,
        override val seq: Long,
        override val hlc: Hlc,
        /** The chapter's label, once a device has sent one: for display where its source is not installed. */
        val chapterTitle: String? = null,
        val chapterNumber: Double? = null,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
    }

    /** Where to resume a novel: the chapter opened last, not the furthest one. */
    data class Resume(
        val novelId: String,
        val chapterId: String,
        val anchor: String? = null,
        override val seq: Long,
        override val hlc: Hlc,
        /** The label of the chapter [chapterId] names. */
        val chapterTitle: String? = null,
        val chapterNumber: Double? = null,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.RESUME, novelId)
    }

    /** The record was deleted. */
    data class Deleted(override val ref: RecordRef, override val seq: Long, override val hlc: Hlc) : SyncRecord

    /** A kind this version does not keep. Its stamp still counts; its content is skipped. */
    data class Other(override val ref: RecordRef, override val seq: Long, override val hlc: Hlc) : SyncRecord
}

/** Set a value, or clear it. */
sealed interface Choice<out T> {
    data class Set<T>(val value: T) : Choice<T>
    data object Clear : Choice<Nothing>
}

/**
 * A library membership intent. [baseRevision] is the membership revision this
 * device had seen when the user made the choice, 0 if none. The service compares
 * it so that a removal beats an add made without seeing it.
 */
data class Membership(val inLibrary: Boolean, val baseRevision: Long)

enum class ReadCause { EXPLICIT, AUTOMATIC, BULK }

data class ReadIntent(val read: Boolean, val cause: ReadCause)

/**
 * An edit made on this device: "set this value", never an increment, so sending it
 * twice changes nothing. A field group left null is not touched.
 */
sealed interface SyncEdit {
    val target: RecordRef

    data class PutNovel(
        val novelId: String,
        val sourceId: Long,
        val novelUrl: String,
        val membership: Membership? = null,
        val snapshot: NovelSnapshot? = null,
        val overrides: NovelOverrides? = null,
        val category: Choice<String>? = null,
        /** 1 to 10. */
        val rating: Choice<Int>? = null,
        /**
         * Imported books only: keep this file, uploaded first, in the Book Locker. It must be
         * the file [novelUrl] names under [LocalBooks.SOURCE_ID]. The service refuses a file
         * that restates another size or format for a hash it holds.
         */
        val file: NovelFile? = null,
    ) : SyncEdit {
        init {
            require(rating !is Choice.Set || rating.value in 1..10) { "A rating is from 1 to 10" }
            require(file == null || (sourceId == LocalBooks.SOURCE_ID && novelUrl == file.novelUrl)) {
                "A file belongs to the imported book its hash names"
            }
        }

        override val target get() = RecordRef(RecordKind.NOVEL, novelId)
    }

    /** Creates the category when it is new; a new one needs [name]. */
    data class PutCategory(
        val categoryId: String,
        val name: String? = null,
        val order: Int? = null,
        val hidden: Boolean? = null,
    ) : SyncEdit {
        init {
            require(order == null || order in 0..10_000) { "A category's order is from 0 to 10000" }
        }

        override val target get() = RecordRef(RecordKind.CATEGORY, categoryId)
    }

    /** Final for ordinary edits: a new category needs a new id. */
    data class DeleteCategory(val categoryId: String) : SyncEdit {
        override val target get() = RecordRef(RecordKind.CATEGORY, categoryId)
    }

    data class PutChapterState(
        val chapterId: String,
        val novelId: String,
        val chapterUrl: String,
        val read: ReadIntent? = null,
        /** Epoch milliseconds. The service refuses a value after the edit's own stamp, or before [EARLIEST_FIRST_READ]. */
        val firstReadAt: Long? = null,
        val progress: ChapterProgress? = null,
        /**
         * With [chapterNumber], the chapter's label: one field group. With neither, the
         * label sync has is not touched. With only one, the other is cleared. An edit may
         * hold a label and nothing else. A value [SyncLimits] does not allow is sent as none.
         */
        val chapterTitle: String? = null,
        val chapterNumber: Double? = null,
    ) : SyncEdit {
        override val target get() = RecordRef(RecordKind.CHAPTER_STATE, chapterId)
    }

    /**
     * Sets where to resume a novel. It is one value: a newer one with no [anchor] or no
     * label clears what the older one had, which was of another place.
     */
    data class PutResume(
        val novelId: String,
        val chapterId: String,
        val anchor: String? = null,
        val chapterTitle: String? = null,
        val chapterNumber: Double? = null,
        /**
         * Local-only outbox flag (never sent over the wire): true when this device already knew
         * [chapterId] was read when the user opened it (a genuine reread).
         */
        val knownRead: Boolean = false,
    ) : SyncEdit {
        override val target get() = RecordRef(RecordKind.RESUME, novelId)
    }
}

/** 1 January 2020 UTC, before any Grimoire release. The service refuses an earlier first read. */
const val EARLIEST_FIRST_READ = 1_577_836_800_000L

/** Why the service refused one edit. Nothing was written for it. */
enum class Rejection {
    /** The stamp is too far ahead of the service's time. The engine re-stamps and sends again. */
    CLOCK_AHEAD,
    INVALID_FIRST_READ,
    ID_MISMATCH,
    BASE_REVISION_REQUIRED,
    CATEGORY_NAME_REQUIRED,
    RECORD_TOO_LARGE,
    QUOTA_EXCEEDED,

    /** The service could not read the edit at all. */
    INVALID,

    /** A reason this version does not know. */
    OTHER,
}

/** What the service did with one edit. */
sealed interface EditResult {
    enum class Outcome {
        /** The edit changed the record. */
        APPLIED,

        /** The record already held this value. */
        ALREADY_APPLIED,

        /** A newer or stronger state won. */
        SUPERSEDED,
    }

    /** [record] is the record after this push, whichever edit won. */
    data class Accepted(val outcome: Outcome, val record: SyncRecord) : EditResult

    /**
     * [serverTime] comes with [Rejection.CLOCK_AHEAD]: the time to re-stamp against.
     * [detail] says more, for a Book Locker file: see [BookFileRefusal].
     */
    data class Rejected(val reason: Rejection, val serverTime: Long? = null, val detail: String? = null) : EditResult
}
