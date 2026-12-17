package io.grimoire.reading.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random

class HiddenPinTest {
    private val salt = ByteArray(16) { it.toByte() }

    /** The vector every platform checks: Android and desktop must derive the same verifier. */
    @Test fun theSharedVectorDerivesTheSameVerifierEverywhere() {
        val hash = HiddenPin.hash("2468", salt, 310_000)
        assertEquals(HiddenPinHash("pbkdf2-sha256", 310_000, "AAECAwQFBgcICQoLDA0ODw", "PWr8NDWg72tfA6E2UezL_2M2K2tHBpG-5K5iGYNJb5M"), hash)
        assertTrue(hash.isValid)
        assertTrue(HiddenPin.verify("2468", hash))
    }

    @Test fun aNewHashHasItsOwnSaltAndTheDefaultCount() {
        val first = HiddenPin.create("0000", Random(1))
        val second = HiddenPin.create("0000", Random(2))
        assertEquals(HiddenPin.ALGORITHM, first.algorithm)
        assertEquals(310_000, first.iterations)
        assertEquals(22, first.salt.length)
        assertEquals(43, first.verifier.length)
        assertNotEquals(first.salt, second.salt)
        assertNotEquals(first.verifier, second.verifier)
        assertTrue(HiddenPin.verify("0000", first))
        assertTrue(HiddenPin.verify("0000", second))
    }

    @Test fun onlyThePinItWasMadeFromVerifies() {
        val hash = HiddenPin.hash("2468", salt)
        for (other in listOf("2469", "24680", "8642", "02468")) assertFalse(other, HiddenPin.verify(other, hash))
        // The same length and all but one byte the same.
        val bytes = Base64.getUrlDecoder().decode(hash.verifier).also { it[31] = (it[31].toInt() xor 1).toByte() }
        assertFalse(HiddenPin.verify("2468", hash.copy(verifier = HiddenPin.encode(bytes))))
    }

    @Test fun aStoredHashIsCheckedWithItsOwnCount() {
        for (iterations in listOf(100_000, 1_000_000)) {
            val hash = HiddenPin.hash("1234", salt, iterations)
            assertEquals(iterations, hash.iterations)
            assertTrue(HiddenPin.verify("1234", hash))
            // The same PIN with the default count derives another verifier.
            assertFalse(HiddenPin.verify("1234", hash.copy(iterations = 310_000)))
        }
    }

    @Test fun aPinIsFourToEightAsciiDigits() {
        for (pin in listOf("0000", "1234", "12345678", "00000000")) assertTrue(pin, HiddenPin.isValidPin(pin))
        for (pin in listOf("", "123", "123456789", "12a4", " 1234", "1234 ", "١٢٣٤", "１２３４", "12-4", "+123")) {
            assertFalse(pin, HiddenPin.isValidPin(pin))
            assertThrows(IllegalArgumentException::class.java) { HiddenPin.hash(pin, salt) }
        }
    }

    @Test fun anInvalidPinNeverVerifies() {
        val hash = HiddenPin.hash("1234", salt)
        assertFalse(HiddenPin.verify("123", hash))
        assertFalse(HiddenPin.verify("١٢٣٤", hash))
    }

    @Test fun onlyAHashInTheModelsBoundsIsValid() {
        val good = HiddenPin.hash("1234", salt)
        val bad = listOf(
            good.copy(algorithm = "sha256"),
            good.copy(iterations = 99_999),
            good.copy(iterations = 1_000_001),
            good.copy(salt = good.salt.dropLast(1)),
            good.copy(salt = good.salt + "A"),
            good.copy(salt = good.salt + "=="),
            good.copy(salt = Base64.getEncoder().encodeToString(ByteArray(16) { -1 })),
            // The last character carries spare bits; only zeros are the canonical text.
            good.copy(salt = good.salt.dropLast(1) + "x"),
            good.copy(verifier = good.verifier.dropLast(1)),
            good.copy(verifier = good.verifier.replaceRange(0, 1, "+")),
        )
        for (hash in bad) {
            assertFalse(hash.salt + " " + hash.verifier, hash.isValid)
            assertFalse(HiddenPin.verify("1234", hash))
        }
        assertThrows(IllegalArgumentException::class.java) { HiddenPin.hash("1234", ByteArray(15)) }
        assertThrows(IllegalArgumentException::class.java) { HiddenPin.hash("1234", salt, 99_999) }
    }

    @Test fun aHashKeepsItsSecretsOutOfLogs() {
        val hash = HiddenPin.hash("1234", salt)
        assertFalse(hash.toString().contains(hash.salt))
        assertFalse(hash.toString().contains(hash.verifier))
    }

    @Test fun aLockIsValidOnlyWithAPinWhenOnAndWithoutOneWhenOff() {
        val pin = HiddenPin.hash("1234", salt)
        assertTrue(HiddenLock.enabled(pin).isValid)
        assertTrue(HiddenLock.DISABLED.isValid)
        assertFalse(HiddenLock(true, null).isValid)
        assertFalse(HiddenLock(false, pin).isValid)
        assertFalse(HiddenLock(true, pin.copy(iterations = 1)).isValid)
    }
}
