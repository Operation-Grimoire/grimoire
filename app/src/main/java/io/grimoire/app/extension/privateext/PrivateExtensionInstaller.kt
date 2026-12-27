package io.grimoire.app.extension.privateext

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.app.extension.InstallSelection
import io.grimoire.app.extension.ParsedExtensionArchive
import io.grimoire.app.extension.StagedExtension
import io.grimoire.app.extension.SigningGroup
import io.grimoire.app.extension.ExistingExtensionCopy
import io.grimoire.app.extension.ExtensionInfo
import io.grimoire.app.extension.ExtensionInstallException
import io.grimoire.app.extension.ExtensionInstallFailureReason
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.ExtensionOrigin
import io.grimoire.app.extension.ExtensionPackageParser
import io.grimoire.app.extension.ExtensionTrust
import io.grimoire.app.extension.InstallState
import io.grimoire.app.extension.repo.ApkTooLargeException
import io.grimoire.app.extension.repo.ExtensionInstaller
import io.grimoire.app.extension.repo.HashMismatchException
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads (or copies from a local fixture), verifies (§2.2), atomically
 * commits read-only to `filesDir/exts/<pkg>.ext`, and refreshes [ExtensionManager].
 *
 * No dex code is ever loaded before commit succeeds.
 */
@Singleton
class PrivateExtensionInstaller internal constructor(
    private val downloader: ExtensionInstaller,
    private val store: PrivateExtensionStore,
    private val trust: ExtensionTrust,
    private val parse: (File) -> ParsedExtensionArchive?,
    private val installed: (String) -> ExistingExtensionCopy?,
    private val awaitReady: suspend () -> Unit,
    private val refresh: suspend (String) -> ExtensionInfo?,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        downloader: ExtensionInstaller,
        store: PrivateExtensionStore,
        parser: ExtensionPackageParser,
        trust: ExtensionTrust,
        manager: ExtensionManager,
    ) : this(
        downloader, store, trust,
        { parser.parseArchive(context.packageManager, it) },
        { parser.getInstalledPackageSummary(context.packageManager, it) },
        manager::awaitReady,
        { manager.refresh(); manager.findInstalledInfo(it) },
    )

    internal suspend fun stage(selection: InstallSelection, onState: (InstallState) -> Unit): StagedExtension {
        awaitReady()
        val entry = selection.entry
        val file = store.newStagingFile(entry.pkg)
        try {
            val expected = entry.sha256?.takeIf { it.isNotBlank() }
            if (expected == null && !selection.system) {
                throw ExtensionInstallException(ExtensionInstallFailureReason.MISSING_SHA256, "Missing digest")
            }
            selection.requireCurrent()
            val download = downloader.downloadToFile(entry.url, file, expected) { read, total ->
                onState(InstallState.Downloading(read, total))
            }.getOrElse { throw mapDownloadError(it) }
            check(file.setReadOnly())
            onState(InstallState.Verifying)
            val parsed = parse(file)
            // A digest-less custom listing is allowed only in system mode.
            // Bind the exact downloaded bytes to this selection in either mode.
            val bound = selection.copy(entry = entry.copy(sha256 = expected ?: download.sha256))
            trust.verifyArchive(
                bound.entry, selection.repo.indexUrl, download.sha256, parsed,
                installed(entry.pkg), readExistingPrivateCopy(entry.pkg),
                selection.reinstall, tofuApproved = true, system = selection.system,
            )
            return StagedExtension(bound, file, download.sha256, requireNotNull(parsed?.currentSigner))
                .also { it.checkIdentity(parsed?.currentSigner) }
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    internal suspend fun recheck(apk: StagedExtension) {
        val parsed = parse(apk.file)
        apk.checkIdentity(parsed?.currentSigner)
        trust.verifyArchive(
            apk.entry, apk.repo.indexUrl, apk.digest, parsed,
            installed(apk.entry.pkg), readExistingPrivateCopy(apk.entry.pkg),
            apk.selection.reinstall, tofuApproved = true, system = apk.selection.system,
        )
    }

    internal suspend fun commit(apk: StagedExtension, approval: SigningGroup?) {
        verifyAndCommit(
            apk.file, apk.digest, apk.entry, apk.repo.indexUrl,
            apk.selection.reinstall, tofuApproved = approval == apk.group, onState = {}, staged = apk,
        )
    }

    /**
     * Local-file entry point running the exact same verify + read-only commit +
     * hot-reload pipeline as [commit], without HTTP. Used by instrumented tests.
     */
    suspend fun installFromFile(
        sourceFile: File,
        entry: RemoteExtension,
        repoIndexUrl: String,
        allowReinstall: Boolean = false,
        tofuApproved: Boolean = false,
        onState: (InstallState) -> Unit = {},
    ): Result<ExtensionInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val staging = store.newStagingFile(entry.pkg)
            var committed = false
            try {
                val sha256 = copyAndHash(sourceFile, staging, ExtensionInstaller.DEFAULT_MAX_APK_BYTES)
                val info = verifyAndCommit(
                    stagingFile = staging,
                    actualSha256 = sha256,
                    entry = entry,
                    repoIndexUrl = repoIndexUrl,
                    allowReinstall = allowReinstall,
                    tofuApproved = tofuApproved,
                    onState = onState,
                )
                committed = true
                info
            } finally {
                if (!committed) staging.delete()
            }
        }
    }

    private suspend fun verifyAndCommit(
        stagingFile: File,
        actualSha256: String,
        entry: RemoteExtension,
        repoIndexUrl: String,
        allowReinstall: Boolean,
        tofuApproved: Boolean,
        onState: (InstallState) -> Unit,
        staged: StagedExtension? = null,
    ): ExtensionInfo {
        val committedInfo = store.withPackageLock(entry.pkg) {
            onState(InstallState.Verifying)
            val parsed = parse(stagingFile)
            val existingShared = installed(entry.pkg)
            val existingPrivate = readExistingPrivateCopy(entry.pkg)

            val verifiedSigners = trust.verifyArchive(
                entry = entry,
                repoIndexUrl = repoIndexUrl,
                actualSha256 = actualSha256,
                archive = parsed,
                existingShared = existingShared,
                existingPrivate = existingPrivate,
                allowReinstall = allowReinstall,
                tofuApproved = tofuApproved,
            )

            val validArchive = requireNotNull(parsed)
            onState(InstallState.Installing)

            val receipt = PrivateExtensionReceipt(
                pkg = entry.pkg,
                versionCode = validArchive.versionCode,
                versionName = validArchive.versionName,
                sha256 = actualSha256,
                signerSha256 = verifiedSigners,
                repoIndexUrl = repoIndexUrl,
                installedAt = System.currentTimeMillis(),
                minApi = validArchive.minimumApiVersion,
            )

            staged?.checkIdentity(validArchive.currentSigner)
            staged?.selection?.requireCurrent()
            val targetExt = try {
                store.commitLocked(entry.pkg, stagingFile, receipt)
            } catch (t: Throwable) {
                throw ExtensionInstallException(
                    ExtensionInstallFailureReason.COMMIT_FAILED,
                    "Failed to commit private extension ${entry.pkg}: ${t.message}",
                    cause = t,
                )
            }

            if (!trust.isOfficialRepo(repoIndexUrl)) {
                trust.recordTrust(repoIndexUrl, entry.pkg, verifiedSigners)
            }

            validArchive.toExtensionInfo(
                origin = ExtensionOrigin.PRIVATE,
                apkPath = targetExt.path,
                contentKey = "${targetExt.length()}:${targetExt.lastModified()}:$actualSha256",
            )
        }

        return refresh(entry.pkg) ?: committedInfo
    }

    private fun readExistingPrivateCopy(pkg: String): ExistingExtensionCopy? {
        val receipt = store.readReceipt(pkg)
        if (receipt != null && receipt.signerSha256.isNotEmpty()) {
            return ExistingExtensionCopy(
                versionCode = receipt.versionCode,
                signerSha256 = receipt.signerSha256,
            )
        }
        val existingFile = runCatching { store.extFile(pkg) }.getOrNull()
        if (existingFile == null || !existingFile.isFile) return null
        val parsed = parse(existingFile) ?: return null
        return ExistingExtensionCopy(
            versionCode = parsed.versionCode,
            signerSha256 = parsed.signerSha256,
        )
    }

    private fun copyAndHash(source: File, destination: File, maxBytes: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        source.inputStream().use { input ->
            destination.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw ExtensionInstallException(
                            ExtensionInstallFailureReason.FILE_TOO_LARGE,
                            "Extension archive exceeded maximum size of $maxBytes bytes.",
                        )
                    }
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun mapDownloadError(error: Throwable): Throwable = when (error) {
        is HashMismatchException -> ExtensionInstallException(
            ExtensionInstallFailureReason.HASH_MISMATCH,
            error.message ?: "Hash mismatch",
            cause = error,
        )
        is ApkTooLargeException -> ExtensionInstallException(
            ExtensionInstallFailureReason.FILE_TOO_LARGE,
            error.message ?: "APK too large",
            cause = error,
        )
        else -> error
    }
}
