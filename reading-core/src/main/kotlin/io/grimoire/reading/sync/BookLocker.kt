package io.grimoire.reading.sync

import java.io.File
import java.io.InputStream

/** Whether the account can keep files in the Book Locker, and how much it holds. */
data class BookLockerStatus(
    /** False when the deployment has no Book Locker storage: nothing is uploaded, and the library syncs as ever. */
    val enabled: Boolean,
    /** Bytes the account's Book Locker holds, when the service says. */
    val bookBytes: Long? = null,
    /** The account's Book Locker limit in bytes, when the service says. */
    val bookStorageLimitBytes: Long? = null,
    val trial: Boolean = false,
    /** RFC 3339 UTC timestamp when the trial ends, only when [trial] is true and reported by the service. */
    val trialEndsAt: String? = null,
) {
    /** Whether a file of [size] bytes fits under the limit, as far as this status knows. */
    fun fits(size: Long): Boolean {
        val held = bookBytes ?: return true
        val limit = bookStorageLimitBytes ?: return true
        return held + size <= limit
    }
}

/** What `GET /v1/account` says of the Book Locker. A service from before it has none. */
val AccountSummary.bookLocker: BookLockerStatus
    get() = BookLockerStatus(
        enabled = bookLockerEnabled == true,
        bookBytes = bookBytes,
        bookStorageLimitBytes = bookStorageLimitBytes,
        trial = isTrial,
        trialEndsAt = trialEndsAt,
    )

/** The answer to `POST /v1/books/upload`. */
sealed interface BookUpload {
    /** The locker holds this file already: there is nothing to upload. */
    data object Exists : BookUpload

    /**
     * A presigned `PUT`, valid until [expiresAt] (RFC 3339), that must carry exactly
     * [requiredHeaders] and the file's bytes. It never carries the account's token.
     */
    data class Required(val uploadUrl: String, val expiresAt: String?, val requiredHeaders: Map<String, String>) : BookUpload
}

/** The answer to `GET /v1/books/{novelId}/download`: a presigned `GET` for [file]. */
data class BookDownload(val downloadUrl: String, val expiresAt: String, val file: NovelFile)

/** The answer to `DELETE /v1/books/{novelId}/file`: the novel without its file, and what the locker holds now. */
data class DeletedBookFile(val novel: SyncRecord.Novel, val bookBytes: Long)

/**
 * The service refused the Book Locker file of a `putNovel` (see [SyncReport.fileRefusals]).
 * The novel synced without it.
 */
data class BookFileRefusal(val novelId: String, val file: NovelFile, val reason: Reason, val detail: String?) {
    val source get() = novelId != SyncIds.novelId(LocalBooks.SOURCE_ID, file.novelUrl)

    enum class Reason {
        /** The novel, format, hash or size do not agree, or the file restates another size or format for its hash. */
        INVALID_FILE,

        /** No upload of that file was found: upload it again. */
        FILE_MISSING,

        /** The file was removed under a takedown notice and cannot be stored again for this novel. */
        FILE_BLOCKED,

        /** The deployment has no Book Locker storage. */
        LOCKER_UNAVAILABLE,

        /** The file would take the account past its Book Locker storage limit. */
        STORAGE_EXCEEDED,

        /** A reason this version does not know. */
        OTHER,
    }

    companion object {
        /** The refusal [result] gives the file of an edit, or null when it says nothing of a file. */
        fun of(novelId: String, file: NovelFile, result: EditResult.Rejected): BookFileRefusal? {
            val detail = result.detail
            val reason = when {
                detail == "invalid_file" -> Reason.INVALID_FILE
                detail == "file_missing" -> Reason.FILE_MISSING
                detail == "file_blocked" -> Reason.FILE_BLOCKED
                detail == "book_locker_unavailable" -> Reason.LOCKER_UNAVAILABLE
                detail == "book_storage" -> Reason.STORAGE_EXCEEDED
                // Only a file brings a detail: one this version does not know is still about it.
                detail != null -> Reason.OTHER
                else -> return null
            }
            return BookFileRefusal(novelId, file, reason, detail)
        }
    }
}

/**
 * Which novels of sources may have the details of their file sent. The answer comes from one look at all of them.
 * [holds] is asked directly before the request leaves, and cannot wait for anything: a shelf can be locked, a book
 * removed, its permission taken back or an account left while the look or an access token took its time. It answers
 * for all of these.
 */
class SourceFileConsent(val novelIds: Set<String>, val holds: () -> Boolean = { true })

/** The novels that may go. Nothing suspends between the last question and the return. */
internal suspend fun standing(ask: suspend () -> SourceFileConsent): Set<String> {
    repeat(CONSENT_ATTEMPTS) {
        val answer = ask()
        if (answer.holds()) return answer.novelIds
    }
    // It changes faster than it can be asked. The file waits for the next sync.
    return emptySet()
}

private const val CONSENT_ATTEMPTS = 5

/** A source edit lost its file stamp. Keep the local copy and use the pulled record for cloud actions. */
data class BookFileConflict(val novelId: String, val requested: NovelFile, val held: NovelFile?)

/** A Book Locker request the service, or the store it hands files to, refused. */
open class BookLockerException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The deployment has no Book Locker storage (HTTP 503). Try again later; the library still syncs. */
class BookLockerUnavailableException(message: String) : BookLockerException(message)

/** The file would take the account past its Book Locker limit (HTTP 402). */
class BookStorageExceededException(
    val bookBytes: Long?,
    val bookStorageLimitBytes: Long?,
    message: String,
) : BookLockerException(message) {
    val pause: SyncPause? get() = SyncPause.forQuota("book_storage", bookStorageLimitBytes = bookStorageLimitBytes)
}

/** The file was removed under a takedown notice and cannot be stored again for this novel (HTTP 403). */
class BookFileBlockedException(val novelId: String?, message: String) : BookLockerException(message)

/** The novel does not exist for this account, or has no file in the Book Locker (HTTP 404). */
class BookNotFoundException(val novelId: String?, message: String) : BookLockerException(message)

/** The edition changed while the removal prompt was open. Refresh before offering removal again. */
class BookFileChangedException(message: String) : BookLockerException(message)

/** The file is larger than the Book Locker takes ([LocalBooks.MAX_FILE_SIZE]). Nothing was sent. */
class BookFileTooLargeException(val size: Long) :
    BookLockerException("A book file is at most ${LocalBooks.MAX_FILE_SIZE} bytes; this one is $size")

/** The bytes are not the file they were to be: another hash, or another size. Nothing was kept. */
class BookFileMismatchException(message: String) : BookLockerException(message)

/** A presigned upload or download failed: [status] is the store's answer, null when none came. Try again later. */
class BookTransferException(val status: Int?, message: String, cause: Throwable? = null) : BookLockerException(message, cause)

/** The file could not be written on this device, as on a full disk ([cause]). Nothing was kept. */
class BookNotWrittenException(cause: java.io.IOException) : BookLockerException("The book file could not be written", cause)

/**
 * Carries a Book Locker file to or from a presigned URL. It sends no header the caller
 * did not give, and never the account's token. It follows no redirect.
 *
 * One call is one request on the wire, always. Its caller asked directly before whether the file may go or come, so
 * an HTTP client that connects again, follows a `Retry-After` or replays a body by itself has to be told not to.
 *
 * Both calls throw [java.io.IOException] when no answer arrived.
 */
interface BookFileTransport {
    /** `PUT`s the [length] bytes [body] opens to [url], with exactly [headers]. Returns the status. */
    suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int

    /** `GET`s [url] and hands [read] the status, the length the answer gives if any, and the body. */
    suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T
}

/**
 * The Book Locker: the account's own copies of imports and source EPUBs. Files move only
 * through presigned URLs. Uploading a file does not keep it: a `putNovel` with the file
 * does, in a sync (see [SyncEdit.PutNovel.file]).
 *
 * Calls of the service report a failure of the network, the sign-in or the account as
 * a [SyncRemoteException], and one of the Book Locker as a [BookLockerException].
 */
interface BookLockerRemote {
    /** `GET /v1/account`: whether the locker takes files, and how full it is. */
    suspend fun status(): BookLockerStatus

    /** `POST /v1/books/upload` for [file]. */
    suspend fun prepareUpload(file: NovelFile): BookUpload

    /**
     * Uploads [file], whose bytes [open] gives, unless the locker holds it already. True when
     * bytes were sent. Then keep it with a `putNovel` that holds [file].
     */
    suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean

    /** Prepare an EPUB using the source identity and the latest features for this account. */
    suspend fun prepareUpload(sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures): BookUpload =
        throw UnsupportedOperationException("Source uploads are unavailable")

    /** Upload an EPUB without changing the identity of its source novel. */
    suspend fun upload(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures, open: () -> InputStream,
    ): Boolean = throw UnsupportedOperationException("Source uploads are unavailable")

    /**
     * [consent] is asked before every request that says something of the file: after the access token is there, and
     * again before the bytes. Null means that it was withdrawn. Do not queue a file then.
     */
    suspend fun uploadIfAllowed(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
        consent: suspend () -> SourceFileConsent, open: () -> InputStream,
    ): Boolean? = throw UnsupportedOperationException("Guarded source uploads are unavailable")

    /** `GET /v1/books/{novelId}/download`. */
    suspend fun prepareDownload(novelId: String): BookDownload

    /**
     * Downloads the file of [novelId] to [target]. The bytes go to a file next to it first,
     * and take its place only when their size and SHA-256 are the file's: [target] is
     * never left half written. [expected], when given, is the file the device asks for;
     * the locker must hold that one. Required for source novels. Returns the file.
     */
    suspend fun download(novelId: String, target: File, expected: NovelFile? = null): NovelFile

    /** As above. [beforeRequest] runs right before each request it sends, and what it throws ends the download. */
    suspend fun download(novelId: String, target: File, expected: NovelFile?, beforeRequest: suspend () -> Unit): NovelFile {
        beforeRequest()
        return download(novelId, target, expected)
    }

    /** `DELETE /v1/books/{novelId}/file`: deletes the cloud copy. The novel and every device's copy stay. */
    suspend fun deleteFile(novelId: String): DeletedBookFile

    /** Remove only the displayed source edition. Throws [BookFileChangedException] if it changed. */
    suspend fun deleteFile(novelId: String, expectedSha256: String): DeletedBookFile =
        throw UnsupportedOperationException("Source removal is unavailable")
}
