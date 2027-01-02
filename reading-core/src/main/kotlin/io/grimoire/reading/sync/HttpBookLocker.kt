package io.grimoire.reading.sync

import io.grimoire.reading.sync.SyncHttpClient.Companion.number
import io.grimoire.reading.sync.SyncHttpClient.Companion.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * [BookLockerRemote] over HTTP. It reaches the service as [HttpSyncRemote] does, with the
 * same address rules, headers and token refresh, and moves file bytes with [files].
 *
 * A presigned URL is `https://`. Plain `http://` to this device's own address is taken
 * only when the service itself is on this device's own address, as in tests.
 */
class HttpBookLocker private constructor(
    private val http: SyncHttpClient,
    private val files: BookFileTransport,
) : BookLockerRemote {
    constructor(
        endpoint: String,
        token: suspend (forceRefresh: Boolean) -> String?,
        transport: SyncTransport,
        files: BookFileTransport,
    ) : this(SyncHttpClient(endpoint, token, transport, canRefresh = true), files)

    constructor(
        session: SyncSession,
        transport: SyncTransport,
        files: BookFileTransport,
    ) : this(SyncHttpClient(session.endpoint, session::idToken, transport, canRefresh = true), files)

    private val loopbackService: Boolean = URI(http.endpoint).let {
        it.scheme.equals("http", ignoreCase = true) && SyncUrls.loopback(it.host)
    }

    override suspend fun status(): BookLockerStatus =
        http.read(http.call("GET", "/v1/account")) { json ->
            readAccountSummary(json).bookLocker
        }

    override suspend fun prepareUpload(file: NovelFile): BookUpload =
        prepareUpload(LocalBooks.SOURCE_ID, file.novelUrl, file, SyncFeatures())

    override suspend fun prepareUpload(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
    ): BookUpload = prepare(sourceId, novelUrl, file, features, beforeSend = null)

    private suspend fun prepare(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures, beforeSend: (suspend () -> Unit)?,
    ): BookUpload {
        if (file.size > LocalBooks.MAX_FILE_SIZE) throw BookFileTooLargeException(file.size)
        val novelId = SyncIds.novelId(sourceId, novelUrl)
        val source = sourceId != LocalBooks.SOURCE_ID
        if (source && !features.sourceBookFiles) throw BookLockerUnavailableException("Source uploads are disabled")
        SyncEdit.PutNovel(novelId, sourceId, novelUrl, file = file) // Validate before asking for a signed URL.
        val body = buildJsonObject {
            put("novelId", novelId)
            if (source) {
                put("sourceId", sourceId.toString())
                put("novelUrl", novelUrl)
            }
            put("sha256", file.sha256)
            put("size", file.size)
            put("format", file.format)
            put("mediaType", file.mediaType)
            file.fileName?.let { put("fileName", it) }
        }
        return http.read(http.call("POST", "/v1/books/upload", body, beforeSend) { bookError(it, upload = true) }) { json ->
            val answer = readBookUpload(json)
            if (answer is BookUpload.Required && !SyncUrls.isPresignedUrl(answer.uploadUrl, loopbackService)) {
                throw IllegalArgumentException("An upload address that is not HTTPS")
            }
            answer
        }
    }

    override suspend fun upload(file: NovelFile, open: () -> InputStream): Boolean =
        upload(LocalBooks.SOURCE_ID, file.novelUrl, file, SyncFeatures(), open)

    override suspend fun upload(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures, open: () -> InputStream,
    ): Boolean = send(sourceId, novelUrl, file, features, beforeSend = null, open)

    override suspend fun uploadIfAllowed(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
        consent: suspend () -> SourceFileConsent, open: () -> InputStream,
    ): Boolean? {
        val novelId = SyncIds.novelId(sourceId, novelUrl)
        return try {
            send(sourceId, novelUrl, file, features, { if (novelId !in standing(consent)) throw ConsentWithdrawn() }, open)
        } catch (_: ConsentWithdrawn) {
            null
        }
    }

    private class ConsentWithdrawn : Exception()

    private suspend fun send(
        sourceId: Long, novelUrl: String, file: NovelFile, features: SyncFeatures,
        beforeSend: (suspend () -> Unit)?, open: () -> InputStream,
    ): Boolean {
        val upload = prepare(sourceId, novelUrl, file, features, beforeSend) as? BookUpload.Required ?: return false
        // Exactly what the store signed. The token never goes to it.
        val headers = upload.requiredHeaders.ifEmpty {
            mapOf(
                "Content-Length" to file.size.toString(),
                "Content-Type" to file.mediaType,
                "x-amz-checksum-sha256" to LocalBooks.checksumHeader(file.sha256),
            )
        }
        val status = try {
            beforeSend?.invoke()
            files.put(upload.uploadUrl, headers, file.size, open)
        } catch (_: IOException) {
            throw BookTransferException(null, "Upload failed at ${URI(upload.uploadUrl).host}")
        }
        if (status !in 200..299) throw BookTransferException(status, "The store refused the upload (HTTP $status)")
        return true
    }

    override suspend fun prepareDownload(novelId: String): BookDownload = prepareDownload(novelId, null)

    private suspend fun prepareDownload(novelId: String, beforeSend: (suspend () -> Unit)?): BookDownload =
        http.read(http.call("GET", "/v1/books/${SyncHttpClient.percent(novelId)}/download", null, beforeSend) { bookError(it, upload = false) }) { json ->
            val answer = readBookDownload(json)
            if (!SyncUrls.isPresignedUrl(answer.downloadUrl, loopbackService)) {
                throw IllegalArgumentException("A download address that is not HTTPS")
            }
            answer
        }

    override suspend fun download(novelId: String, target: File, expected: NovelFile?): NovelFile = fetch(novelId, target, expected, null)

    override suspend fun download(novelId: String, target: File, expected: NovelFile?, beforeRequest: suspend () -> Unit): NovelFile =
        fetch(novelId, target, expected, beforeRequest)

    private suspend fun fetch(novelId: String, target: File, expected: NovelFile?, beforeRequest: (suspend () -> Unit)?): NovelFile {
        val download = prepareDownload(novelId, beforeRequest)
        val file = download.file
        if (SyncIds.novelId(LocalBooks.SOURCE_ID, file.novelUrl) != novelId &&
            (expected == null || file.format != LocalBookFormat.EPUB.wire)
        ) {
            throw BookFileMismatchException("The locker named a file of another novel")
        }
        if (expected != null && !expected.sameEdition(file)) {
            throw BookFileMismatchException("The locker holds another file than the one asked for")
        }
        val folder = target.absoluteFile.parentFile ?: throw IOException("No folder for $target")
        return withContext(Dispatchers.IO) {
            val running = currentCoroutineContext()
            folder.mkdirs()
            val temp = File(folder, ".${target.name}.${UUID.randomUUID()}.part")
            try {
                val (size, sha256) = try {
                    beforeRequest?.invoke()
                    files.get(download.downloadUrl) { status, length, body ->
                        if (status !in 200..299) throw BookTransferException(status, "The store refused the download (HTTP $status)")
                        if (length != null && length != file.size) {
                            throw BookFileMismatchException("The store sent $length bytes for a file of ${file.size}")
                        }
                        copyChecked(body, temp, file.size) { running.ensureActive() }
                    }
                } catch (_: IOException) {
                    throw BookTransferException(null, "Download failed at ${URI(download.downloadUrl).host}")
                }
                if (size != file.size) throw BookFileMismatchException("The store sent $size bytes for a file of ${file.size}")
                if (sha256 != file.sha256) throw BookFileMismatchException("The bytes are not the file: another SHA-256")
                move(temp, target)
                file
            } finally {
                temp.delete()
            }
        }
    }

    override suspend fun deleteFile(novelId: String): DeletedBookFile =
        http.read(http.call("DELETE", "/v1/books/${SyncHttpClient.percent(novelId)}/file", special = { bookError(it, upload = false) }), ::readDeletedBookFile)

    override suspend fun deleteFile(novelId: String, expectedSha256: String): DeletedBookFile {
        require(LocalBooks.isSha256(expectedSha256))
        val path = "/v1/books/${SyncHttpClient.percent(novelId)}/file?expectedSha256=$expectedSha256"
        return http.read(http.call("DELETE", path, special = { bookError(it, upload = false) }), ::readDeletedBookFile)
    }

    private fun bookError(response: SyncHttpResponse, upload: Boolean): Exception? =
        bookError(response, upload, URI(http.endpoint).host)

    private companion object {
        /** Copies at most [limit] bytes to [target], and hashes them. More than [limit] is no copy of the file. */
        fun copyChecked(body: InputStream, target: File, limit: Long, goOn: () -> Unit): Pair<Long, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            writing { target.outputStream() }.use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    goOn()
                    val read = body.read(buffer)
                    if (read < 0) break
                    size += read
                    if (size > limit) throw BookFileMismatchException("The store sent more than the file's $limit bytes")
                    digest.update(buffer, 0, read)
                    writing { out.write(buffer, 0, read) }
                }
                writing { out.fd.sync() }
            }
            return size to LocalBooks.hex(digest.digest())
        }

        /** A full disk is no failure of the network. */
        inline fun <T> writing(write: () -> T): T = try {
            write()
        } catch (failure: IOException) {
            throw BookNotWrittenException(failure)
        }

        fun move(from: File, to: File) {
            try {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** The Book Locker's own errors. A bare status says as much only where no other error has it. */
        fun bookError(response: SyncHttpResponse, upload: Boolean, host: String): Exception? {
            val error = try {
                Json.parseToJsonElement(response.body) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            val type = error?.text("__type")?.substringAfterLast('#')
            val reason = error?.text("reason")
            val quotaCode = error?.text("quotaCode")
            val said = "Book Locker request to $host failed (HTTP ${response.status})"
            val storageExceeded = type == "BookStorageExceededException" ||
                (type == "PlanLimitException" && reason == "book_storage") ||
                (quotaCode == "book_storage" && (type == "ServiceQuotaExceededException" || response.status == 402)) ||
                (upload && type == null && response.status == 402 && quotaCode == null && reason == null)
            return when {
                response.status == 409 && reason == "file_changed" -> BookFileChangedException(said)
                storageExceeded ->
                    BookStorageExceededException(error?.number("bookBytes"), error?.number("bookStorageLimitBytes"), said)
                type == "BookFileBlockedException" -> BookFileBlockedException(error.text("novelId"), said)
                type == "BookNotFoundException" || (type == null && response.status == 404) ->
                    BookNotFoundException(error?.text("novelId"), said)
                type == "BookLockerUnavailableException" -> BookLockerUnavailableException(said)
                else -> null
            }
        }
    }
}
