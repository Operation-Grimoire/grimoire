package io.grimoire.reading.sync

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random

/**
 * Sync identities. Database row ids are device-local and never leave the device.
 *
 * Novel and chapter ids are derived from the source and its URLs, so two devices
 * that add the same novel offline arrive at the same record. The service derives
 * them again and refuses an edit whose id does not match. Category and device ids
 * are random and made on the device.
 */
object SyncIds {
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"
    private const val HEX = "0123456789ABCDEF"
    private const val LENGTH = 26
    private const val EPUB_PREFIX = "epub:sha256:"
    private val EPUB_NOVEL_URL = Regex("^epub:sha256:[0-9a-f]{64}$")

    fun novelId(sourceId: Long, novelUrl: String): String =
        "nvl_" + derive("grimoire.novel.v1", sourceId.toString(), novelUrl)

    fun chapterId(novelId: String, chapterUrl: String): String =
        "chp_" + derive("grimoire.chapter.v1", novelId, chapterUrl)

    /** Derives the deterministic `rep_` sync id from a canonical repository [locator]. */
    fun repoId(locator: String): String =
        "rep_" + derive("grimoire.repo.v1", locator)

    /**
     * Canonical novel URL for an EPUB identified by its SHA-256 digest:
     * `"epub:sha256:<64 lowercase hex>"`.
     */
    fun epubNovelUrl(sha256Hex: String): String {
        require(sha256Hex.length == 64 && sha256Hex.all(::isHexDigit)) {
            "EPUB SHA-256 digest must be 64 hexadecimal characters"
        }
        return EPUB_PREFIX + sha256Hex.lowercase()
    }

    /**
     * Normalizes an EPUB chapter `href` relative to [opfPath]'s directory into a
     * canonical container-relative path with optional `#fragment`:
     * - Replaces `\` with `/`.
     * - Resolves relative paths against [opfPath]'s directory; leading `/` is container-root relative.
     * - Decodes valid `%XX` sequences per segment (leaving `+` and malformed `%` literal),
     *   collapses `.` and `..` (clamped at root), and strips leading `/`.
     * - Re-encodes every non-unreserved byte (outside `[A-Za-z0-9-._~]`) as uppercase `%XX`.
     * - Omits `#` when the fragment is absent or empty; otherwise applies the same
     *   percent-encoding normalization to the fragment.
     */
    fun normalizeEpubChapterHref(opfPath: String, rawHref: String): String {
        val trimmed = rawHref.trim()
        val hashAt = trimmed.indexOf('#')
        val rawPath = (if (hashAt >= 0) trimmed.substring(0, hashAt) else trimmed).replace('\\', '/')
        val rawFragment = if (hashAt >= 0) trimmed.substring(hashAt + 1) else null
        require(rawPath.isNotEmpty()) { "EPUB chapter href has an empty path" }

        val stack = ArrayDeque<ByteArray>()
        if (!rawPath.startsWith("/")) {
            val normalizedOpf = opfPath.trim().replace('\\', '/')
            if (normalizedOpf.isNotEmpty()) {
                val opfSegments = resolvePathSegments(normalizedOpf, ArrayDeque())
                if (!normalizedOpf.endsWith("/") && opfSegments.isNotEmpty()) {
                    opfSegments.removeLast()
                }
                stack.addAll(opfSegments)
            }
        }
        resolvePathSegments(rawPath, stack)
        require(stack.isNotEmpty()) { "EPUB chapter href resolves to an empty path" }

        val normalizedPath = stack.joinToString("/") { canonicalPercentEncode(it) }
        return if (rawFragment.isNullOrEmpty()) {
            normalizedPath
        } else {
            "$normalizedPath#${canonicalPercentEncode(percentDecodeBytes(rawFragment))}"
        }
    }

    /**
     * Canonical chapter URL for an EPUB chapter:
     * `"<epubNovelUrl>/<normalizedPath>"` or `"<epubNovelUrl>/<normalizedPath>#<fragment>"`.
     */
    fun epubChapterUrl(epubNovelUrl: String, opfPath: String, rawHref: String): String {
        require(EPUB_NOVEL_URL.matches(epubNovelUrl)) {
            "Invalid canonical EPUB novel URL"
        }
        return "$epubNovelUrl/${normalizeEpubChapterHref(opfPath, rawHref)}"
    }

    /** Derives the canonical `grimoire.novel.v1` sync id for an EPUB book. */
    fun epubNovelId(localSourceId: Long, sha256Hex: String): String =
        novelId(localSourceId, epubNovelUrl(sha256Hex))

    /** Derives the canonical `grimoire.chapter.v1` sync id for an EPUB chapter. */
    fun epubChapterId(novelId: String, epubNovelUrl: String, opfPath: String, rawHref: String): String =
        chapterId(novelId, epubChapterUrl(epubNovelUrl, opfPath, rawHref))

    fun newCategoryId(random: Random = SecureRandom()): String = "cat_" + random(random)

    fun newDeviceId(random: Random = SecureRandom()): String = "dev_" + random(random)

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun resolvePathSegments(path: String, stack: ArrayDeque<ByteArray>): ArrayDeque<ByteArray> {
        for (segment in path.split('/')) {
            if (segment.isEmpty()) continue
            val bytes = percentDecodeBytes(segment)
            when {
                bytes.isEmpty() -> Unit
                bytes.size == 1 && bytes[0] == '.'.code.toByte() -> Unit
                bytes.size == 2 && bytes[0] == '.'.code.toByte() && bytes[1] == '.'.code.toByte() ->
                    if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(bytes)
            }
        }
        return stack
    }

    private fun percentDecodeBytes(text: String): ByteArray {
        val out = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length) {
                val hi = hexValue(text[i + 1])
                val lo = hexValue(text[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (c.code < 0x80) {
                out.write(c.code)
                i++
            } else {
                val codePoint = text.codePointAt(i)
                val charCount = Character.charCount(codePoint)
                out.write(text.substring(i, i + charCount).toByteArray(Charsets.UTF_8))
                i += charCount
            }
        }
        return out.toByteArray()
    }

    private fun canonicalPercentEncode(bytes: ByteArray): String = buildString(bytes.size) {
        for (byte in bytes) {
            val unsigned = byte.toInt() and 0xFF
            val c = unsigned.toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") {
                append(c)
            } else {
                append('%').append(HEX[(unsigned ushr 4) and 0xF]).append(HEX[unsigned and 0xF])
            }
        }
    }

    /** 26 random base32 characters: 130 bits. */
    internal fun random(random: Random): String =
        base32(ByteArray(17).also(random::nextBytes)).take(LENGTH)

    /** SHA-256 over the tag, a zero byte, then each part behind its big-endian length. */
    private fun derive(tag: String, vararg parts: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(tag.toByteArray(Charsets.UTF_8))
        hash.update(0)
        for (part in parts) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            val size = bytes.size
            hash.update(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
            hash.update(bytes)
        }
        return base32(hash.digest()).take(LENGTH)
    }

    /** Lowercase RFC 4648 base32 without padding. */
    private fun base32(bytes: ByteArray): String {
        val text = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                text.append(ALPHABET[(buffer ushr bits) and 31])
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (bits > 0) text.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return text.toString()
    }
}
