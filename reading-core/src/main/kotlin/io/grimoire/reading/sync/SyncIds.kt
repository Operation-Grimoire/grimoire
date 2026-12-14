package io.grimoire.reading.sync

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
    private const val LENGTH = 26

    fun novelId(sourceId: Long, novelUrl: String): String =
        "nvl_" + derive("grimoire.novel.v1", sourceId.toString(), novelUrl)

    fun chapterId(novelId: String, chapterUrl: String): String =
        "chp_" + derive("grimoire.chapter.v1", novelId, chapterUrl)

    fun newCategoryId(random: Random = SecureRandom()): String = "cat_" + random(random)

    fun newDeviceId(random: Random = SecureRandom()): String = "dev_" + random(random)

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
