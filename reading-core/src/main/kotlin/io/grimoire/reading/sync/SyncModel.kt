package io.grimoire.reading.sync

/** Optional sync protocol features advertised by the service on push and pull answers. */
data class SyncFeatures(
    val chapterMarks: Boolean = false,
    val pushCursor: Boolean = false,
    val blocks: Boolean = false,
    val actions: Boolean = false,
    val extensions: Boolean = false,
    /** Only new source uploads and attachments need this. Reading and deleting existing files always work. */
    val sourceBookFiles: Boolean = false,
)

/** One chapter in a whole-list mark ([ChapterMarks] / [SyncEdit.PutChapterMarks]). */
data class ChapterMark(
    val chapterUrl: String,
    val chapterTitle: String? = null,
    val chapterNumber: Double? = null,
)

/** A whole-list read/unread mark sent in one push when the service supports `chapterMarks`. */
data class ChapterMarks(
    val novelId: String,
    val read: Boolean,
    val cause: ReadCause,
    val hlc: Hlc,
    val firstReadAt: Long? = null,
    val chapters: List<ChapterMark>,
) {
    init {
        require(chapters.isNotEmpty() && chapters.size <= MAX_CHAPTERS) {
            "A chapter marks list holds 1 to $MAX_CHAPTERS chapters"
        }
        require(read || firstReadAt == null) { "firstReadAt is sent only with read = true" }
        require(chapters.mapTo(HashSet(chapters.size)) { it.chapterUrl }.size == chapters.size) {
            "A chapter marks list must not name the same chapter address twice"
        }
    }

    companion object {
        /** Maximum chapters in a single `chapterMarks` push. */
        const val MAX_CHAPTERS = 2_000

        /** Maximum UTF-8 byte length of a `PushChanges` request body carrying a `chapterMarks` list. */
        const val MAX_BODY_BYTES = 900_000

        /** Fewer chapters than this are queued as single [SyncEdit.PutChapterState] edits rather than a list. */
        const val MIN_LIST_SIZE = 10
    }
}

/** Inclusive range of sequence numbers written by a whole-list mark. */
data class SeqRange(val first: Long, val last: Long)

/** Chapters of a whole-list mark the service refused to save, by 0-based position in the sent list. */
data class RefusedMarks(
    val reason: Rejection,
    val quotaCode: String? = null,
    val chapters: List<Int>,
)

/** Details of an applied whole-list mark. */
data class ChapterMarksApplied(
    val seqs: SeqRange? = null,
    val records: List<SyncRecord.ChapterState> = emptyList(),
    val pullNeeded: Boolean = false,
    val absent: List<Int> = emptyList(),
    val refused: List<RefusedMarks> = emptyList(),
)

/** What the service did with a whole-list mark in a push. */
sealed interface ChapterMarksResult {
    data class Applied(val applied: ChapterMarksApplied) : ChapterMarksResult
    data class Rejected(val reason: Rejection, val serverTime: Long? = null) : ChapterMarksResult
}

/** One chapter row inside a pulled [ChapterBlock]. */
data class ChapterBlockRow(
    val chapterUrl: String? = null,
    val chapterId: String? = null,
    val removed: Boolean = false,
    val chapterTitle: String? = null,
    val chapterNumber: Double? = null,
    val progress: ChapterProgress? = null,
    val read: Boolean? = null,
    val hlc: Hlc? = null,
    val firstReadAt: Long? = null,
    val noFirstRead: Boolean = false,
) {
    init {
        require(removed || chapterUrl != null) { "A non-removed block row requires chapterUrl" }
        require(!removed || chapterId != null || chapterUrl != null) { "A removed block row requires chapterId or chapterUrl" }
    }
}

/** Compact block of chapter states returned by a pull when `blocks=true`. */
data class ChapterBlock(
    val novelId: String,
    val seq: Long,
    val read: Boolean,
    val hlc: Hlc,
    val firstReadAt: Long? = null,
    val chapters: List<ChapterBlockRow>,
) {
    init {
        require(chapters.isNotEmpty() && chapters.size <= ChapterMarks.MAX_CHAPTERS) {
            "A chapter block holds 1 to ${ChapterMarks.MAX_CHAPTERS} chapters"
        }
    }

    /** Unpacks every row into the equivalent [SyncRecord.ChapterState] or [SyncRecord.Deleted]. */
    fun expand(): List<SyncRecord> = chapters.map { row ->
        val rowHlc = row.hlc ?: hlc
        val id = row.chapterId ?: SyncIds.chapterId(novelId, checkNotNull(row.chapterUrl))
        if (row.removed) {
            SyncRecord.Deleted(RecordRef(RecordKind.CHAPTER_STATE, id), seq, rowHlc)
        } else {
            SyncRecord.ChapterState(
                chapterId = id,
                novelId = novelId,
                chapterUrl = checkNotNull(row.chapterUrl),
                read = row.read ?: read,
                firstReadAt = if (row.noFirstRead) null else (row.firstReadAt ?: firstReadAt),
                progress = row.progress,
                seq = seq,
                hlc = rowHlc,
                chapterTitle = row.chapterTitle,
                chapterNumber = row.chapterNumber,
            )
        }
    }
}

enum class RecordKind { NOVEL, CATEGORY, CHAPTER_STATE, RESUME, SOURCE, REPO }

/** Platform for extension repository and installed-extension sync. */
enum class ExtensionPlatform { ANDROID, DESKTOP }

/** Android index target on a synced custom extension repository. */
data class AndroidRepoTarget(val indexUrl: String)

/**
 * Desktop index target on a synced custom extension repository.
 * [publicKey], when present, is a canonical 44-character padded base64 Ed25519 key
 * (informational only; never pre-trusted).
 */
data class DesktopRepoTarget(
    val indexUrl: String,
    val publicKey: String? = null,
)

/** One local custom extension repository observed on this device, for seeding and slot filling. */
data class LocalExtensionRepo(
    val indexUrl: String,
    val name: String? = null,
    val platform: ExtensionPlatform,
    val publicKey: String? = null,
)

/** One local installed extension observed on this device, for seeding. */
data class LocalInstalledExtension(
    val packageName: String,
    /** Raw index URL of the owning repository (official or custom), or null if orphaned/sideloaded. */
    val repoIndexUrl: String?,
    val name: String? = null,
    val lang: String? = null,
)

/** One non-blocking per-mutation extension limit refusal returned by the service. */
data class ExtensionLimitRefusal(
    val target: RecordRef,
    val kind: Kind,
) {
    enum class Kind { REPOS, SOURCES }
}

/** Fixed machine-readable refusal codes on extension mutations (Section 3 of extension sync v5). */
object ExtensionRefusalCodes {
    const val REPOS = "repos"
    const val SOURCES = "sources"
    const val NOT_FOUND = "not_found"
    const val EXTENSIONS_DISABLED = "extensions_disabled"
}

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
        /** The file the Book Locker holds. Null when none, or it was deleted from the cloud. */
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

    /** A synced custom extension repository (`g#<repoId>`). */
    data class Repo(
        val repoId: String,
        val added: Boolean,
        val name: String? = null,
        val android: AndroidRepoTarget? = null,
        val desktop: DesktopRepoTarget? = null,
        override val seq: Long,
        override val hlc: Hlc,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.REPO, repoId)
    }

    /** A synced installed extension (`x#<sourceId>`). */
    data class Source(
        val sourceId: String,
        val packageName: String,
        val installed: Boolean,
        override val seq: Long,
        override val hlc: Hlc,
        val repoId: String? = null,
        val name: String? = null,
        val lang: String? = null,
    ) : SyncRecord {
        override val ref get() = RecordRef(RecordKind.SOURCE, sourceId)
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
         * Attach an uploaded file. An import is named by its hash. A source EPUB keeps
         * its address and may have different editions on different devices.
         */
        val file: NovelFile? = null,
    ) : SyncEdit {
        init {
            require(rating !is Choice.Set || rating.value in 1..10) { "A rating is from 1 to 10" }
            if (file != null) {
                require(novelId == SyncIds.novelId(sourceId, novelUrl))
                if (sourceId == LocalBooks.SOURCE_ID) require(novelUrl == file.novelUrl)
                else require(file.format == LocalBookFormat.EPUB.wire)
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

    /**
     * A whole-list read/unread mark for chapters of one novel. Queued as one entry in the
     * outbox so it keeps order with single edits and survives restarts. Sent via `chapterMarks`
     * when the service advertises [SyncFeatures.chapterMarks], or sent as single
     * [PutChapterState] edits in its place when the feature is absent or on a validation error.
     */
    data class PutChapterMarks(
        val novelId: String,
        val read: Boolean,
        val cause: ReadCause,
        /** Epoch milliseconds. Only valid when [read] is true; clamped to the stamp if dated after it. */
        val firstReadAt: Long? = null,
        val chapters: List<ChapterMark>,
    ) : SyncEdit {
        init {
            require(chapters.isNotEmpty() && chapters.size <= ChapterMarks.MAX_CHAPTERS) {
                "A chapter marks list holds 1 to ${ChapterMarks.MAX_CHAPTERS} chapters"
            }
            require(read || firstReadAt == null) { "firstReadAt is sent only with read = true" }
            require(chapters.mapTo(HashSet(chapters.size)) { it.chapterUrl }.size == chapters.size) {
                "A chapter marks list must not name the same chapter address twice"
            }
        }

        override val target get() = RecordRef(RecordKind.NOVEL, novelId)

        /** Converts one [ChapterMark] of this list into the equivalent single edit. */
        fun asSingle(mark: ChapterMark): PutChapterState = PutChapterState(
            chapterId = SyncIds.chapterId(novelId, mark.chapterUrl),
            novelId = novelId,
            chapterUrl = mark.chapterUrl,
            read = ReadIntent(read, cause),
            firstReadAt = firstReadAt,
            progress = null,
            chapterTitle = mark.chapterTitle,
            chapterNumber = mark.chapterNumber,
        )
    }

    /**
     * Adds, updates, fills a platform slot on, or removes a custom extension repository.
     * - Removal: `added = false` with no `name`, `android`, or `desktop`, and `onlyIfMissing = false`.
     * - Add / update / slot fill: carries at least one of `android` or `desktop` (never `name` alone).
     * - [onlyIfMissing] is `true` for automatic writes (first upload, missing-slot fill) and `false`
     *   for explicit reader actions.
     */
    data class PutRepo(
        val repoId: String,
        val added: Boolean? = null,
        val name: String? = null,
        val android: AndroidRepoTarget? = null,
        val desktop: DesktopRepoTarget? = null,
        val onlyIfMissing: Boolean = false,
    ) : SyncEdit {
        override val target get() = RecordRef(RecordKind.REPO, repoId)
    }

    /**
     * Records an extension install or uninstall (`x#<sourceId>`).
     * - Install (`installed = true`): carries [repoId] (`"official"` or `"rep_..."`), plus optional [name]/[lang].
     * - Uninstall (`installed = false`): carries [sourceId], [packageName], `installed = false`, and
     *   `onlyIfMissing = false` only (metadata cleared).
     */
    data class PutSource(
        val sourceId: String,
        val packageName: String,
        val installed: Boolean,
        val repoId: String? = null,
        val name: String? = null,
        val lang: String? = null,
        val onlyIfMissing: Boolean = false,
    ) : SyncEdit {
        override val target get() = RecordRef(RecordKind.SOURCE, sourceId)
    }
}

/** True for repository and installed-extension mutations (sent in separate pushes after library edits). */
val SyncEdit.isExtensionEdit: Boolean
    get() = this is SyncEdit.PutRepo || this is SyncEdit.PutSource

/** True for automatic extension writes (`onlyIfMissing = true`: first upload and missing-slot fills). */
val SyncEdit.isAutomaticExtensionWrite: Boolean
    get() = (this as? SyncEdit.PutRepo)?.onlyIfMissing == true || (this as? SyncEdit.PutSource)?.onlyIfMissing == true

/**
 * Validates and canonicalizes a [SyncEdit.PutRepo] or [SyncEdit.PutSource] against v5 wire and
 * privacy invariants before outbox coalescing or serialization. Returns null for any invalid,
 * non-eligible, non-canonical-ID, name-only, automatic-removal, or payload-bearing-removal edit.
 * Non-extension edits are returned unchanged.
 */
internal fun validateAndNormalizeExtensionEdit(edit: SyncEdit): SyncEdit? {
    return when (edit) {
        is SyncEdit.PutRepo -> {
            if (!SyncRepoUrls.isValidRepoId(edit.repoId)) return null
            if (edit.added == false) {
                if (edit.onlyIfMissing || edit.name != null || edit.android != null || edit.desktop != null) return null
                edit
            } else {
                if (edit.android == null && edit.desktop == null) return null
                val normAndroid = edit.android?.let { target ->
                    val parsed = SyncRepoUrls.classify(target.indexUrl) as? SyncRepoUrl.Eligible ?: return null
                    if (parsed.repoId != edit.repoId) return null
                    AndroidRepoTarget(parsed.normalizedUrl)
                }
                val normDesktop = edit.desktop?.let { target ->
                    val parsed = SyncRepoUrls.classify(target.indexUrl) as? SyncRepoUrl.Eligible ?: return null
                    if (parsed.repoId != edit.repoId) return null
                    if (target.publicKey != null && !SyncRepoUrls.isValidDesktopPublicKey(target.publicKey)) return null
                    DesktopRepoTarget(parsed.normalizedUrl, target.publicKey)
                }
                edit.copy(
                    name = SyncLimits.repoName(edit.name),
                    android = normAndroid,
                    desktop = normDesktop,
                )
            }
        }
        is SyncEdit.PutSource -> {
            val derived = SyncRepoUrls.sourceIdForPackage(edit.packageName) ?: return null
            if (edit.sourceId != derived) return null
            if (!edit.installed) {
                if (edit.onlyIfMissing || edit.repoId != null || edit.name != null || edit.lang != null) return null
                edit
            } else {
                val repoId = edit.repoId ?: return null
                if (!SyncRepoUrls.isValidSourceRepoRef(repoId)) return null
                edit.copy(
                    name = SyncLimits.text(edit.name?.trim())?.trimEnd()?.takeIf { it.isNotEmpty() },
                    lang = SyncLimits.languageTag(edit.lang),
                )
            }
        }
        else -> edit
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
     * [detail] says more, for a Book Locker file (see [BookFileRefusal]) or a repository limit.
     * [quotaCode] names the quota for per-mutation quota refusals (such as `"sources"`).
     */
    data class Rejected(
        val reason: Rejection,
        val serverTime: Long? = null,
        val detail: String? = null,
        val quotaCode: String? = null,
    ) : EditResult
}
