package io.grimoire.app.extension

import io.grimoire.app.extension.privateext.PrivateExtensionReceipt
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PrivateExtensionVerificationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val officialUrl = ExtensionRepository.DEFAULT_REPO_INDEX_URL
    private val customUrl = "https://example.org/custom/index.json"
    private val officialSigner = "64af06095973e42f943c8bd9bdafb4cf168a33cd4d570b381c31e0524eb454de"
    private val otherSigner = "11223344556677889900aabbccddeeff00112233445566778899aabbccddeeff"
    private val goodSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    private fun entry(
        pkg: String = "io.grimoire.extension.en.sample",
        versionCode: Int = 5,
        sha256: String? = goodSha,
        signerSha256: String? = null,
    ) = RemoteExtension(
        name = "Sample",
        pkg = pkg,
        lang = "en",
        baseUrl = "https://sample.test",
        versionCode = versionCode,
        versionName = "1.0.$versionCode",
        apk = "sample.apk",
        url = "https://example.org/sample.apk",
        sha256 = sha256,
        signerSha256 = signerSha256,
    )

    private fun archive(
        packageName: String = "io.grimoire.extension.en.sample",
        versionCode: Long = 5L,
        isGrimoireExtension: Boolean = true,
        sourceClassName: String? = "io.grimoire.extension.en.sample.Sample",
        minimumApiVersion: String? = "1.5",
        hasCode: Boolean = true,
        hasNativeLibs: Boolean = false,
        signerSha256: Set<String> = setOf(officialSigner),
    ) = ParsedExtensionArchive(
        packageName = packageName,
        label = "Grimoire: Sample",
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        isGrimoireExtension = isGrimoireExtension,
        sourceClassName = sourceClassName,
        minimumApiVersion = minimumApiVersion,
        hasCode = hasCode,
        hasNativeLibs = hasNativeLibs,
        signerSha256 = signerSha256,
    )

    private fun expectFailure(reason: ExtensionInstallFailureReason, block: () -> Unit): ExtensionInstallException {
        try {
            block()
            fail("Expected ExtensionInstallException($reason)")
        } catch (e: ExtensionInstallException) {
            assertEquals(reason, e.reason)
            return e
        }
        error("unreachable")
    }

    @Test
    fun happyPathOfficialRepoSucceeds() {
        val signers = verifyPrivateExtensionArchive(
            entry = entry(),
            repoIndexUrl = officialUrl,
            actualSha256 = goodSha,
            archive = archive(),
            hostApiVersion = "1.5.0",
            officialRepoIndexUrl = officialUrl,
            officialSignerSha256 = officialSigner,
        )
        assertEquals(setOf(officialSigner), signers)
    }

    @Test
    fun rejectsMissingShaAndShaMismatch() {
        expectFailure(ExtensionInstallFailureReason.MISSING_SHA256) {
            verifyPrivateExtensionArchive(
                entry = entry(sha256 = null),
                repoIndexUrl = officialUrl,
                actualSha256 = goodSha,
                archive = archive(),
                hostApiVersion = "1.5.0",
                officialRepoIndexUrl = officialUrl,
                officialSignerSha256 = officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.HASH_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry = entry(),
                repoIndexUrl = officialUrl,
                actualSha256 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                archive = archive(),
                hostApiVersion = "1.5.0",
                officialRepoIndexUrl = officialUrl,
                officialSignerSha256 = officialSigner,
            )
        }
    }

    @Test
    fun rejectsCorruptPackageMismatchVersionMismatchMissingMetaNoCodeAndNativeLibs() {
        expectFailure(ExtensionInstallFailureReason.CORRUPT_APK) {
            verifyPrivateExtensionArchive(entry(), officialUrl, goodSha, null, "1.5.0", officialUrl, officialSigner)
        }
        expectFailure(ExtensionInstallFailureReason.PACKAGE_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(packageName = "io.grimoire.extension.en.other"),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.INDEX_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 5), officialUrl, goodSha,
                archive(versionCode = 6),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.NOT_AN_EXTENSION) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(isGrimoireExtension = false),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.NOT_AN_EXTENSION) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(sourceClassName = " "),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.NO_CODE) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(hasCode = false),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.NATIVE_LIBS_NOT_ALLOWED) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(hasNativeLibs = true),
                "1.5.0", officialUrl, officialSigner,
            )
        }
    }

    @Test
    fun rejectsUnsupportedAndMalformedMinApiBeforeCommit() {
        val unsupported = expectFailure(ExtensionInstallFailureReason.API_INCOMPATIBLE) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(minimumApiVersion = "1.6"),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        assertEquals("1.6", unsupported.requiredApi)

        expectFailure(ExtensionInstallFailureReason.API_INCOMPATIBLE) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(minimumApiVersion = "not-a-semver"),
                "1.5.0", officialUrl, officialSigner,
            )
        }
    }

    @Test
    fun rejectsUnsignedWrongOfficialSignerAndWrongIndexPin() {
        expectFailure(ExtensionInstallFailureReason.UNSIGNED) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(signerSha256 = emptySet()),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.SIGNER_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(signerSha256 = setOf(otherSigner)),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        expectFailure(ExtensionInstallFailureReason.SIGNER_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(signerSha256 = officialSigner), customUrl, goodSha,
                archive(signerSha256 = setOf(otherSigner)),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        // Matching index pin on custom repo passes without TOFU prompt.
        val pinned = verifyPrivateExtensionArchive(
            entry(signerSha256 = otherSigner), customUrl, goodSha,
            archive(signerSha256 = setOf(otherSigner)),
            "1.5.0", officialUrl, officialSigner,
        )
        assertEquals(setOf(otherSigner), pinned)
    }

    @Test
    fun enforcesSignerContinuityAgainstSharedAndPrivateCopies() {
        expectFailure(ExtensionInstallFailureReason.SIGNER_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 6), customUrl, goodSha,
                archive(versionCode = 6, signerSha256 = setOf(otherSigner)),
                "1.5.0", officialUrl, officialSigner,
                existingShared = ExistingExtensionCopy(versionCode = 5, signerSha256 = setOf(officialSigner)),
            )
        }
        expectFailure(ExtensionInstallFailureReason.SIGNER_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 6), customUrl, goodSha,
                archive(versionCode = 6, signerSha256 = setOf(otherSigner)),
                "1.5.0", officialUrl, officialSigner,
                existingPrivate = ExistingExtensionCopy(versionCode = 5, signerSha256 = setOf(officialSigner)),
            )
        }
    }

    @Test
    fun customRepoTofuRequiresFirstConfirmationThenAllowsSilentUpdatesWhileSignerMatches() {
        val tofu = expectFailure(ExtensionInstallFailureReason.TOFU_REQUIRED) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 5), customUrl, goodSha,
                archive(versionCode = 5, signerSha256 = setOf(otherSigner)),
                "1.5.0", officialUrl, officialSigner,
            )
        }
        assertEquals("11:22:33:44:55:66:77:88", tofu.signerFingerprint)

        // Approved TOFU passes
        val approved = verifyPrivateExtensionArchive(
            entry(versionCode = 5), customUrl, goodSha,
            archive(versionCode = 5, signerSha256 = setOf(otherSigner)),
            "1.5.0", officialUrl, officialSigner,
            tofuApproved = true,
        )
        assertEquals(setOf(otherSigner), approved)

        // Later update with same trusted signer succeeds silently
        val updated = verifyPrivateExtensionArchive(
            entry(versionCode = 6), customUrl, goodSha,
            archive(versionCode = 6, signerSha256 = setOf(otherSigner)),
            "1.5.0", officialUrl, officialSigner,
            trustedTofuSigners = setOf(otherSigner),
        )
        assertEquals(setOf(otherSigner), updated)

        // Signer change on custom repo fails SIGNER_MISMATCH
        expectFailure(ExtensionInstallFailureReason.SIGNER_MISMATCH) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 6), customUrl, goodSha,
                archive(versionCode = 6, signerSha256 = setOf(officialSigner)),
                "1.5.0", officialUrl, officialSigner,
                trustedTofuSigners = setOf(otherSigner),
            )
        }
    }

    @Test
    fun rejectsDowngradeAndAllowsEqualVersionOnlyOnExplicitRepair() {
        val existing = ExistingExtensionCopy(versionCode = 5, signerSha256 = setOf(officialSigner))
        expectFailure(ExtensionInstallFailureReason.DOWNGRADE) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 4), officialUrl, goodSha,
                archive(versionCode = 4),
                "1.5.0", officialUrl, officialSigner,
                existingPrivate = existing,
            )
        }
        expectFailure(ExtensionInstallFailureReason.ALREADY_INSTALLED) {
            verifyPrivateExtensionArchive(
                entry(versionCode = 5), officialUrl, goodSha,
                archive(versionCode = 5),
                "1.5.0", officialUrl, officialSigner,
                existingPrivate = existing,
                allowReinstall = false,
            )
        }
        val repaired = verifyPrivateExtensionArchive(
            entry(versionCode = 5), officialUrl, goodSha,
            archive(versionCode = 5),
            "1.5.0", officialUrl, officialSigner,
            existingPrivate = existing,
            allowReinstall = true,
        )
        assertEquals(setOf(officialSigner), repaired)
    }

    @Test
    fun archiveZipInspectionDetectsDexCodePresenceAndNativeLibs() {
        val pureJvmZip = File(temp.root, "pure.apk")
        ZipOutputStream(pureJvmZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
        }
        val pureInfo = ExtensionPackageParser.inspectArchiveZip(pureJvmZip)
        assertNotNull(pureInfo)
        assertTrue(pureInfo!!.hasDexCode)
        assertFalse(pureInfo.hasNativeLibs)
        assertTrue(ExtensionPackageParser.archiveContainsDexCode(pureJvmZip))
        assertFalse(ExtensionPackageParser.archiveContainsNativeLibs(pureJvmZip))

        val noDexZip = File(temp.root, "nodex.apk")
        ZipOutputStream(noDexZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
        }
        val noDexInfo = ExtensionPackageParser.inspectArchiveZip(noDexZip)
        assertNotNull(noDexInfo)
        assertFalse(noDexInfo!!.hasDexCode)
        assertFalse(noDexInfo.hasNativeLibs)
        assertFalse(ExtensionPackageParser.archiveContainsDexCode(noDexZip))
        expectFailure(ExtensionInstallFailureReason.NO_CODE) {
            verifyPrivateExtensionArchive(
                entry(), officialUrl, goodSha,
                archive(hasCode = noDexInfo.hasDexCode),
                "1.5.0", officialUrl, officialSigner,
            )
        }

        val nativeZip = File(temp.root, "native.apk")
        ZipOutputStream(nativeZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("lib/arm64-v8a/libnative.so"))
            zos.write(byteArrayOf(4, 5, 6))
            zos.closeEntry()
        }
        val nativeInfo = ExtensionPackageParser.inspectArchiveZip(nativeZip)
        assertNotNull(nativeInfo)
        assertTrue(nativeInfo!!.hasDexCode)
        assertTrue(nativeInfo.hasNativeLibs)
        assertTrue(ExtensionPackageParser.archiveContainsNativeLibs(nativeZip))
    }

    @Test
    fun verifyLoadedPrivateArchiveChecksReceiptSignersOfficialPinAndTofu() = runBlocking {
        val tofu = object : TofuTrustStore {
            val entries = mutableMapOf<String, Set<String>>()
            override suspend fun trustedSigners(repoIndexUrl: String, pkg: String): Set<String>? =
                entries["$repoIndexUrl|$pkg"]
            override suspend fun trust(repoIndexUrl: String, pkg: String, signers: Set<String>) {
                entries["$repoIndexUrl|$pkg"] = signers
            }
            override suspend fun isAnyTrusted(pkg: String, signers: Set<String>): Boolean =
                entries.entries.any { (k, v) -> k.endsWith("|$pkg") && signersMatchForUpdate(v, signers) }
            override suspend fun revoke(pkg: String) {
                entries.keys.removeIf { it.endsWith("|$pkg") }
            }
        }
        val trust = ExtensionTrust(
            tofuStore = tofu,
            officialRepoIndexUrl = officialUrl,
            officialSignerSha256 = officialSigner,
            hostApiVersion = "1.5.0",
        )
        val pkg = "io.grimoire.extension.en.sample"
        val officialReceipt = PrivateExtensionReceipt(
            pkg = pkg,
            versionCode = 5,
            versionName = "1.0.5",
            sha256 = goodSha,
            signerSha256 = setOf(officialSigner),
            repoIndexUrl = officialUrl,
            installedAt = 1000L,
            minApi = "1.5",
        )

        // Valid official archive matching receipt and pin
        assertTrue(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(officialSigner)), officialReceipt))

        // Mismatched receipt signers -> false
        assertFalse(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(otherSigner)), officialReceipt))

        // Official-repo receipt whose recorded signer does not match official pin -> false
        val tamperedOfficialReceipt = officialReceipt.copy(signerSha256 = setOf(otherSigner))
        assertFalse(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(otherSigner)), tamperedOfficialReceipt))

        // Missing receipt with unknown signer and empty TOFU -> false
        assertFalse(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(otherSigner)), null))

        // Missing receipt with pinned official signer -> true
        assertTrue(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(officialSigner)), null))

        // Missing receipt with TOFU-trusted custom signer -> true
        tofu.trust(customUrl, pkg, setOf(otherSigner))
        assertTrue(trust.verifyLoadedPrivateArchive(archive(signerSha256 = setOf(otherSigner)), null))
    }
}
