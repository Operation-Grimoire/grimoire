package io.grimoire.reading.sync

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * The file the Book Locker holds for a novel. Only an imported book uses the hash
 * in its identity. A source EPUB keeps its source id and original address.
 *
 * [format] and [mediaType] are kept as the service sends them, so a format a later
 * version adds still reads. [LocalBooks.file] makes one for a format this version imports.
 */
data class NovelFile(
    /** 64 lowercase hex digits. */
    val sha256: String,
    /** Bytes, from 1 to [LocalBooks.MAX_FILE_SIZE]. */
    val size: Long,
    /** The first part of the novel's URL, such as `epub` or `txt`. */
    val format: String,
    /** Such as `application/epub+zip` or `text/plain`. */
    val mediaType: String,
    /** The name the file was imported under, for downloads. */
    val fileName: String? = null,
) {
    init {
        require(LocalBooks.isSha256(sha256)) { "A file's SHA-256 is 64 lowercase hex digits" }
        require(size in 1..LocalBooks.MAX_FILE_SIZE) { "A book file is from 1 byte to ${LocalBooks.MAX_FILE_SIZE} bytes" }
        require(FORMAT.matches(format)) { "A book format is 1 to 16 lowercase letters and digits" }
        require(mediaType.length in 1..128) { "A media type is 1 to 128 characters" }
        require(fileName == null || fileName.isNotEmpty() && fileName.codePointCount(0, fileName.length) <= SyncLimits.TEXT) {
            "A file name is 1 to ${SyncLimits.TEXT} characters"
        }
    }

    /** Display names and MIME spelling are not edition identifiers. */
    internal fun sameEdition(other: NovelFile?): Boolean =
        other != null && sha256 == other.sha256 && size == other.size && format == other.format

    /** The URL this file would have as a separate import. */
    val novelUrl: String get() = LocalBooks.novelUrl(format, sha256)

    private companion object {
        val FORMAT = Regex("^[a-z0-9]{1,16}$")
    }
}

/** A format of imported book this version reads, with what the Book Locker calls it. */
enum class LocalBookFormat(val wire: String, val mediaType: String) {
    EPUB("epub", "application/epub+zip"),
    TXT("txt", "text/plain"),
    ;

    companion object {
        fun of(wire: String): LocalBookFormat? = entries.firstOrNull { it.wire == wire }
    }
}

/** An imported book by its file: what its canonical URL says. */
data class LocalBookKey(val format: LocalBookFormat, val sha256: String) {
    val novelUrl: String get() = LocalBooks.novelUrl(format.wire, sha256)
    val novelId: String get() = SyncIds.novelId(LocalBooks.SOURCE_ID, novelUrl)
}

/**
 * Identity and checks of imported books (EPUB and TXT files), as every device and the
 * service reckon them. An imported book syncs under the local source [SOURCE_ID] with the
 * URL `<format>:sha256:<hex>`, the SHA-256 of the file's bytes as imported. A device keeps
 * those bytes as they are, so the hash, the upload and every download agree.
 */
object LocalBooks {
    /** The source of every imported book, on the service. A platform may keep another id locally. */
    const val SOURCE_ID = -1L

    /** The largest file the Book Locker takes: 100 MB. */
    const val MAX_FILE_SIZE = 100_000_000L

    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val KEYED = Regex("^([a-z0-9]{1,16}):sha256:([0-9a-f]{64})$")

    fun isSha256(text: String): Boolean = SHA256.matches(text)

    /** `<format>:sha256:<sha256>`. */
    fun novelUrl(format: String, sha256: String): String {
        require(isSha256(sha256)) { "A file's SHA-256 is 64 lowercase hex digits" }
        return "$format:sha256:$sha256"
    }

    /** The key of an imported book's canonical URL, or null for any other URL or a format this version does not read. */
    fun parse(novelUrl: String): LocalBookKey? {
        val match = KEYED.matchEntire(novelUrl) ?: return null
        val format = LocalBookFormat.of(match.groupValues[1]) ?: return null
        return LocalBookKey(format, match.groupValues[2])
    }

    /** The sync id of the imported book with this file. */
    fun novelId(format: LocalBookFormat, sha256: String): String = LocalBookKey(format, sha256).novelId

    /**
     * The name of an imported file as the service takes it: no folders, no control
     * characters, trimmed, and at most [SyncLimits.TEXT] characters. Null when nothing is left.
     */
    fun fileName(raw: String?): String? {
        val base = raw?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
        val clean = buildString {
            var at = 0
            while (at < base.length) {
                val point = base.codePointAt(at)
                when {
                    Character.isWhitespace(point) -> append(' ')
                    Character.isISOControl(point) || Character.getType(point) == Character.FORMAT.toInt() -> Unit
                    else -> appendCodePoint(point)
                }
                at += Character.charCount(point)
            }
        }.trim()
        return SyncLimits.text(clean)?.trim()?.ifEmpty { null }
    }

    /**
     * The [NovelFile] of the book at [novelUrl], a file of [size] bytes. Null when the URL
     * is no canonical imported book or the file is larger than the Book Locker takes.
     */
    fun file(novelUrl: String, size: Long, fileName: String? = null): NovelFile? {
        val key = parse(novelUrl) ?: return null
        if (size !in 1..MAX_FILE_SIZE) return null
        return NovelFile(key.sha256, size, key.format.wire, key.format.mediaType, fileName(fileName))
    }

    /** The SHA-256 of what [input] holds, in lowercase hex. It reads [input] to its end and leaves it open. */
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return hex(digest.digest())
    }

    fun sha256(file: File): String = file.inputStream().use(::sha256)

    /** The value of `x-amz-checksum-sha256`: the 32 bytes of the hash in base64. */
    fun checksumHeader(sha256: String): String {
        require(isSha256(sha256)) { "A file's SHA-256 is 64 lowercase hex digits" }
        val bytes = ByteArray(32) { ((Character.digit(sha256[it * 2], 16) shl 4) or Character.digit(sha256[it * 2 + 1], 16)).toByte() }
        return Base64.getEncoder().encodeToString(bytes)
    }

    internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append("0123456789abcdef"[value ushr 4]).append("0123456789abcdef"[value and 15])
        }
    }
}
