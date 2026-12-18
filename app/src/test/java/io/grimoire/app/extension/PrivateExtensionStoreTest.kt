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
}
