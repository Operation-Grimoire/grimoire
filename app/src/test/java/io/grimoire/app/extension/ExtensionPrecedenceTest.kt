package io.grimoire.app.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionPrecedenceTest {

    private val signerA = "64af06095973e42f943c8bd9bdafb4cf168a33cd4d570b381c31e0524eb454de"
    private val signerB = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    private fun info(
        origin: ExtensionOrigin,
        versionCode: Long,
        signers: Set<String> = setOf(signerA),
    ) = ExtensionInfo(
        packageName = "io.grimoire.extension.en.sample",
        label = "Grimoire: Sample",
        versionName = "1.$versionCode",
        versionCode = versionCode,
        sourceClassName = "io.grimoire.extension.en.sample.Sample",
        apkPath = if (origin == ExtensionOrigin.SHARED) "/data/app/sample.apk" else "/data/files/exts/sample.ext",
        minimumApiVersion = "1.5",
        origin = origin,
        signerSha256 = signers,
    )

    @Test
    fun onlySharedCopyWins() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 5)
        val result = selectExtensionCandidate(shared = shared, private = null)
        assertEquals(ExtensionOrigin.SHARED, result.winner.origin)
        assertTrue(result.winner.hasSharedCopy)
        assertFalse(result.winner.hasPrivateCopy)
        assertNull(result.conflictPrivate)
        assertFalse(result.stalePrivateToDelete)
    }

    @Test
    fun onlyPrivateCopyWins() {
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 5)
        val result = selectExtensionCandidate(shared = null, private = priv)
        assertEquals(ExtensionOrigin.PRIVATE, result.winner.origin)
        assertFalse(result.winner.hasSharedCopy)
        assertTrue(result.winner.hasPrivateCopy)
        assertNull(result.conflictPrivate)
        assertFalse(result.stalePrivateToDelete)
    }

    @Test
    fun differentSignersKeepSharedAndFlagConflict() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 5, signers = setOf(signerA))
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 9, signers = setOf(signerB))
        val result = selectExtensionCandidate(shared = shared, private = priv)
        assertEquals(ExtensionOrigin.SHARED, result.winner.origin)
        assertEquals(5L, result.winner.versionCode)
        assertTrue(result.winner.hasSharedCopy)
        assertTrue(result.winner.hasPrivateCopy)
        assertNotNull(result.conflictPrivate)
        assertEquals(priv, result.conflictPrivate)
        assertFalse(result.stalePrivateToDelete)
    }

    @Test
    fun sameSignerNewerPrivateWinsAndKeepsShadowedSharedFlag() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 5, signers = setOf(signerA))
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 6, signers = setOf(signerA))
        val result = selectExtensionCandidate(shared = shared, private = priv)
        assertEquals(ExtensionOrigin.PRIVATE, result.winner.origin)
        assertEquals(6L, result.winner.versionCode)
        assertTrue(result.winner.hasSharedCopy)
        assertTrue(result.winner.hasPrivateCopy)
        assertNull(result.conflictPrivate)
        assertFalse(result.stalePrivateToDelete)
    }

    @Test
    fun sameSignerNewerSharedWinsAndDeletesStalePrivate() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 7, signers = setOf(signerA))
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 6, signers = setOf(signerA))
        val result = selectExtensionCandidate(shared = shared, private = priv)
        assertEquals(ExtensionOrigin.SHARED, result.winner.origin)
        assertEquals(7L, result.winner.versionCode)
        assertTrue(result.winner.hasSharedCopy)
        assertFalse(result.winner.hasPrivateCopy)
        assertNull(result.conflictPrivate)
        assertTrue(result.stalePrivateToDelete)
    }

    @Test
    fun sameSignerEqualVersionTieBreaksToSharedAndDeletesDuplicatePrivate() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 6, signers = setOf(signerA))
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 6, signers = setOf(signerA))
        val result = selectExtensionCandidate(shared = shared, private = priv)
        assertEquals(ExtensionOrigin.SHARED, result.winner.origin)
        assertTrue(result.winner.hasSharedCopy)
        assertFalse(result.winner.hasPrivateCopy)
        assertNull(result.conflictPrivate)
        assertTrue(result.stalePrivateToDelete)
    }

    @Test
    fun v3KeyRotationAllowsNewerPrivateCarryingPriorSignerInHistory() {
        val shared = info(ExtensionOrigin.SHARED, versionCode = 5, signers = setOf(signerA))
        val priv = info(ExtensionOrigin.PRIVATE, versionCode = 6, signers = setOf(signerA, signerB))
        val result = selectExtensionCandidate(shared = shared, private = priv)
        assertEquals(ExtensionOrigin.PRIVATE, result.winner.origin)
        assertNull(result.conflictPrivate)
    }
}
