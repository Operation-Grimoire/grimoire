package io.grimoire.reading.sync

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Random
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * A hidden-categories PIN as sync and every device keep it: never the PIN, only what
 * checks it. [salt] and [verifier] are base64url without padding.
 */
data class HiddenPinHash(
    val algorithm: String,
    val iterations: Int,
    val salt: String,
    val verifier: String,
) {
    /**
     * Whether this version can check a PIN against it, and the service takes it: the one
     * algorithm, iterations from [HiddenPin.MIN_ITERATIONS] to [HiddenPin.MAX_ITERATIONS],
     * a salt of 16 bytes and a verifier of 32.
     */
    val isValid: Boolean
        get() = algorithm == HiddenPin.ALGORITHM &&
            iterations in HiddenPin.MIN_ITERATIONS..HiddenPin.MAX_ITERATIONS &&
            HiddenPin.decode(salt, HiddenPin.SALT_BYTES) != null &&
            HiddenPin.decode(verifier, HiddenPin.KEY_BYTES) != null

    /** What it is made of stays out of logs. */
    override fun toString() = "HiddenPinHash(algorithm=$algorithm, iterations=$iterations)"
}

/**
 * The hidden-categories PIN: 4 to 8 ASCII digits, checked offline on every device with
 * PBKDF2-HMAC-SHA256 over `"grimoire-hidden-pin:v1:" + pin` (UTF-8), a random salt of 16
 * bytes, and a key of 32 bytes. A new hash takes [ITERATIONS]; a stored one is checked
 * with its own count.
 */
object HiddenPin {
    const val ALGORITHM = "pbkdf2-sha256"
    const val ITERATIONS = 310_000
    const val MIN_ITERATIONS = 100_000
    const val MAX_ITERATIONS = 1_000_000
    const val SALT_BYTES = 16
    const val KEY_BYTES = 32
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 8

    private const val CONTEXT = "grimoire-hidden-pin:v1:"

    /** 4 to 8 of the ASCII digits `0` to `9`, and nothing else. */
    fun isValidPin(pin: String): Boolean = pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }

    /** A new hash of [pin], with a new salt. Throws [IllegalArgumentException] for a PIN [isValidPin] refuses. */
    fun create(pin: String, random: Random = SecureRandom()): HiddenPinHash =
        hash(pin, ByteArray(SALT_BYTES).also(random::nextBytes), ITERATIONS)

    /** The hash of [pin] with [salt] and [iterations]: the same on every platform. */
    fun hash(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): HiddenPinHash {
        require(isValidPin(pin)) { "A PIN is 4 to 8 digits" }
        require(salt.size == SALT_BYTES) { "A salt is $SALT_BYTES bytes" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Iterations from $MIN_ITERATIONS to $MAX_ITERATIONS" }
        return HiddenPinHash(ALGORITHM, iterations, encode(salt), encode(derive(pin, salt, iterations)))
    }

    /**
     * Whether [pin] is the one [hash] was made from. False, and nothing derived, for a PIN
     * or a hash that is not valid. The comparison takes the same time wherever it differs.
     */
    fun verify(pin: String, hash: HiddenPinHash): Boolean {
        if (!isValidPin(pin) || !hash.isValid) return false
        val salt = decode(hash.salt, SALT_BYTES) ?: return false
        val expected = decode(hash.verifier, KEY_BYTES) ?: return false
        return MessageDigest.isEqual(derive(pin, salt, hash.iterations), expected)
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val password = (CONTEXT + pin).toCharArray()
        val spec = PBEKeySpec(password, salt, iterations, KEY_BYTES * 8)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            password.fill('\u0000')
        }
    }

    private val encoder = Base64.getUrlEncoder().withoutPadding()

    internal fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /**
     * The [size] bytes [text] holds in base64url without padding, or null for anything
     * else: another alphabet, padding, a length that is not exactly [size] bytes, or
     * spare bits that are not zero.
     */
    internal fun decode(text: String, size: Int): ByteArray? {
        if (text.length != (size * 8 + 5) / 6) return null
        if (!text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return null
        val bytes = try {
            Base64.getUrlDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        // Only one text stands for the bytes: the one they encode to.
        return bytes.takeIf { it.size == size && encode(it) == text }
    }
}
