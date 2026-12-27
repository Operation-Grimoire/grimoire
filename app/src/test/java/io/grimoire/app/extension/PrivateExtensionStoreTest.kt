package io.grimoire.app.extension

import io.grimoire.app.extension.privateext.PrivateExtensionReceipt
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PrivateExtensionStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store() = PrivateExtensionStore(File(temp.root, "exts"))

    private fun receipt(pkg: String, versionCode: Long, sha: String = "abc") = PrivateExtensionReceipt(
        pkg = pkg,
        versionCode = versionCode,
        versionName = "1.$versionCode",
        sha256 = sha,
        signerSha256 = setOf("64af06095973e42f943c8bd9bdafb4cf168a33cd4d570b381c31e0524eb454de"),
        repoIndexUrl = "https://example.org/index.json",
        installedAt = 1000L + versionCode,
        minApi = "1.5",
    )

    @Test
    fun commitMarksFileReadOnlyAndWritesReceipt() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.sample"
        val part = store.newStagingFile(pkg)
        part.writeText("apk-v1")

        val committed = store.commit(pkg, part, receipt(pkg, 1, sha = "sha1"))
        assertTrue(committed.isFile)
        assertFalse("Committed .ext must be read-only for Android 14+ DCL", committed.canWrite())
        assertFalse("Staging .part must be moved away", part.exists())
        assertEquals("apk-v1", committed.readText())

        val storedReceipt = store.readReceipt(pkg)
        assertNotNull(storedReceipt)
        assertEquals(1L, storedReceipt!!.versionCode)
        assertEquals("sha1", storedReceipt.sha256)
        assertEquals(committed.length(), storedReceipt.fileLength)
    }

    @Test
    fun commitReplacesPreviousVersionAtomicallyAndPreservesReadOnly() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.sample"

        val v1 = store.newStagingFile(pkg).apply { writeText("apk-v1") }
        store.commit(pkg, v1, receipt(pkg, 1, sha = "sha1"))

        val v2 = store.newStagingFile(pkg).apply { writeText("apk-v2-longer") }
        val committed = store.commit(pkg, v2, receipt(pkg, 2, sha = "sha2"))

        assertFalse(committed.canWrite())
        assertEquals("apk-v2-longer", committed.readText())
        assertEquals(2L, store.readReceipt(pkg)?.versionCode)
    }

    @Test
    fun failedCommitDeletesStagingAndKeepsPreviousExtensionIntact() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.sample"

        val v1 = store.newStagingFile(pkg).apply { writeText("apk-v1") }
        val existing = store.commit(pkg, v1, receipt(pkg, 1, sha = "sha1"))

        // Missing staging file fails without touching existing .ext or receipt
        val missingPart = store.newStagingFile(pkg)
        assertFalse(missingPart.exists())
        try {
            store.commit(pkg, missingPart, receipt(pkg, 2, sha = "sha2"))
            fail("Expected commit failure for missing staging file")
        } catch (_: Exception) {
            // expected
        }
        assertTrue(existing.isFile)
        assertEquals("apk-v1", existing.readText())
        assertEquals(1L, store.readReceipt(pkg)?.versionCode)
    }

    @Test
    fun startupSweepCleansStagingOrphanReceiptsAndUnparseableReceiptlessExts() = runBlocking {
        val store = store()
        val goodPkg = "io.grimoire.extension.en.good"
        val validNoReceiptPkg = "io.grimoire.extension.en.valid_no_receipt"
        val corruptNoReceiptPkg = "io.grimoire.extension.en.corrupt_no_receipt"

        val goodPart = store.newStagingFile(goodPkg).apply { writeText("good") }
        store.commit(goodPkg, goodPart, receipt(goodPkg, 1))

        val leftoverPart = store.newStagingFile("io.grimoire.extension.en.leftover").apply { writeText("half") }
        val orphanReceipt = store.receiptFile("io.grimoire.extension.en.orphan").apply { writeText("{}") }
        val validNoReceiptExt = store.extFile(validNoReceiptPkg).apply { writeText("valid") }
        val corruptNoReceiptExt = store.extFile(corruptNoReceiptPkg).apply { writeText("corrupt") }

        store.sweepOnStartup { file -> file.name.startsWith(validNoReceiptPkg) }

        assertFalse("Leftover .staging file must be swept", leftoverPart.exists())
        assertFalse("Orphan receipt must be swept", orphanReceipt.exists())
        assertFalse("Unparseable .ext without receipt must be swept", corruptNoReceiptExt.exists())
        assertTrue("Parseable .ext without receipt must be kept", validNoReceiptExt.isFile)
        assertTrue("Committed extension must remain", store.extFile(goodPkg).isFile)
        assertNotNull(store.readReceipt(goodPkg))
    }

    @Test
    fun canonicalPathGuardRejectsTraversalAndOutsideFiles() {
        val store = store()
        for (bad in listOf("../escape", "a/b", "a\\b", "..", "", "   ")) {
            try {
                store.extFile(bad)
                fail("Must reject package name: '$bad'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
        val outside = File(temp.root, "outside.ext").apply { writeText("nope") }
        assertFalse(store.isInsideStore(outside))
        val inside = store.extFile("io.grimoire.extension.en.safe")
        assertTrue(store.isInsideStore(inside))
    }

    @Test
    fun concurrentCommitsForSamePackageSerializeCleanly() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.concurrent"
        val jobs = (1..8).map { i ->
            async(Dispatchers.IO) {
                val part = store.newStagingFile(pkg).apply { writeText("payload-$i") }
                store.commit(pkg, part, receipt(pkg, i.toLong(), sha = "sha-$i"))
            }
        }
        jobs.awaitAll()

        val finalExt = store.extFile(pkg)
        val finalReceipt = store.readReceipt(pkg)
        assertTrue(finalExt.isFile)
        assertFalse(finalExt.canWrite())
        assertNotNull(finalReceipt)
        assertEquals("payload-${finalReceipt!!.versionCode}", finalExt.readText())
        assertTrue(store.delete(pkg))
        assertFalse(finalExt.exists())
        assertNull(store.readReceipt(pkg))
    }

    @Test
    fun deleteIfVersionAtMostPreservesConcurrentlyCommittedNewerVersion() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.racetest"

        val v5 = store.newStagingFile(pkg).apply { writeText("v5") }
        store.commit(pkg, v5, receipt(pkg, 5, sha = "sha5"))

        // Concurrent installer commits v6 before stale scan tries to sweep v5.
        val v6 = store.newStagingFile(pkg).apply { writeText("v6") }
        store.commit(pkg, v6, receipt(pkg, 6, sha = "sha6"))

        val deleted = store.deleteIfVersionAtMost(pkg, maxVersionCode = 5L)
        assertFalse("Must not delete newly committed v6 when sweeping <= v5", deleted)
        assertTrue(store.extFile(pkg).isFile)
        assertEquals("v6", store.extFile(pkg).readText())
        assertEquals(6L, store.readReceipt(pkg)?.versionCode)

        // Sweeping with maxVersionCode >= 6 deletes v6 cleanly.
        assertTrue(store.deleteIfVersionAtMost(pkg, maxVersionCode = 6L))
        assertFalse(store.extFile(pkg).exists())
        assertNull(store.readReceipt(pkg))
    }

    @Test
    fun deleteIfVersionAtMostReceiptlessBranchChecksLengthAndLastModified() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.receiptless"
        val ext = store.extFile(pkg)
        ext.parentFile!!.mkdirs()
        ext.writeText("receiptless-payload")
        assertNull(store.readReceipt(pkg))

        val length = ext.length()
        val lastModified = ext.lastModified()

        // Mismatched length must not delete the file.
        assertFalse(
            store.deleteIfVersionAtMost(
                pkg = pkg,
                maxVersionCode = 5L,
                expectedLength = length + 1L,
                expectedLastModified = lastModified,
            ),
        )
        assertTrue(ext.isFile)

        // Mismatched lastModified must not delete the file.
        assertFalse(
            store.deleteIfVersionAtMost(
                pkg = pkg,
                maxVersionCode = 5L,
                expectedLength = length,
                expectedLastModified = lastModified - 1_000L,
            ),
        )
        assertTrue(ext.isFile)

        // Matching length and lastModified deletes the receiptless file.
        assertTrue(
            store.deleteIfVersionAtMost(
                pkg = pkg,
                maxVersionCode = 5L,
                expectedLength = length,
                expectedLastModified = lastModified,
            ),
        )
        assertFalse(ext.exists())
    }

    @Test
    fun renameFailureInCommitRestoresPreviousReceiptAndDeletesStaging() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.rollback"

        val v1 = store.newStagingFile(pkg).apply { writeText("apk-v1") }
        val extFile = store.commit(pkg, v1, receipt(pkg, 1, sha = "sha1"))
        assertEquals(1L, store.readReceipt(pkg)?.versionCode)

        // Force File.renameTo(targetExt) to fail on POSIX by replacing targetExt with a non-empty directory.
        assertTrue(extFile.delete())
        assertTrue(extFile.mkdir())
        File(extFile, "blocker").writeText("block")

        val v2 = store.newStagingFile(pkg).apply { writeText("apk-v2") }
        try {
            store.commit(pkg, v2, receipt(pkg, 2, sha = "sha2"))
            fail("Expected IOException when renameTo target is a non-empty directory")
        } catch (e: IOException) {
            assertTrue(
                "Expected post-receipt rename failure, got: ${e.message}",
                e.message?.contains("Failed to atomically commit extension") == true,
            )
        }

        assertFalse("Failed staging .part must be deleted", v2.exists())
        val restored = store.readReceipt(pkg)
        assertNotNull("Previous v1 receipt must be restored after rename failure", restored)
        assertEquals(1L, restored!!.versionCode)
        assertEquals("sha1", restored.sha256)
    }

    @Test
    fun firstInstallRenameFailureDeletesNewlyWrittenReceiptAndStaging() = runBlocking {
        val store = store()
        val pkg = "io.grimoire.extension.en.firstfail"

        // Create a non-empty directory at targetExt so first-install renameTo fails after writing receipt.
        val targetExt = store.extFile(pkg)
        targetExt.parentFile!!.mkdirs()
        assertTrue(targetExt.mkdir())
        File(targetExt, "blocker").writeText("block")

        val v1 = store.newStagingFile(pkg).apply { writeText("apk-v1") }
        try {
            store.commit(pkg, v1, receipt(pkg, 1, sha = "sha1"))
            fail("Expected IOException when renameTo target is a non-empty directory")
        } catch (e: IOException) {
            assertTrue(
                "Expected post-receipt rename failure, got: ${e.message}",
                e.message?.contains("Failed to atomically commit extension") == true,
            )
        }

        assertFalse("Failed staging .part must be deleted", v1.exists())
        assertFalse("Newly written receipt must be rolled back on first-install failure", store.receiptFile(pkg).exists())
        assertNull(store.readReceipt(pkg))
    }

    @Test fun siblingSymlinkCannotBeCommittedAsAnExtension() = runBlocking {
        val store = store()
        val pkg = "com.example.test"
        val original = store.newStagingFile(pkg).apply { writeText("original") }
        val link = store.newStagingFile(pkg)
        java.nio.file.Files.createSymbolicLink(link.toPath(), original.toPath())
        assertTrue(runCatching { store.commit(pkg, link, receipt(pkg, 1)) }.exceptionOrNull() is IOException)
        assertFalse(store.extFile(pkg).exists())
        assertEquals("original", original.readText())
    }
}
