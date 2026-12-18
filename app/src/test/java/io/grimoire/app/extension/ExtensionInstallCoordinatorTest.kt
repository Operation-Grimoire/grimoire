package io.grimoire.app.extension

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ExtensionInstallCoordinatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val officialRepo = RepoEntity(
        id = 1,
        name = "Grimoire Extensions",
        indexUrl = ExtensionRepository.DEFAULT_REPO_INDEX_URL,
    )
    private val customRepo = RepoEntity(
        id = 2,
        name = "Community Repo",
        indexUrl = "https://community.example/index.json",
    )

    private fun remote(
        index: Int,
        sha256: String? = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    ) = RemoteExtension(
        name = "Ext $index",
        pkg = "io.grimoire.extension.en.ext$index",
        lang = "en",
        baseUrl = "https://ext$index.test",
        versionCode = 2,
        versionName = "1.2",
        apk = "ext$index.apk",
        url = "https://example.org/ext$index.apk",
        sha256 = sha256,
    )

    private fun installedItem(index: Int): ExtensionItem.Installed {
        val rem = remote(index)
        val loaded = LoadedExtension(
            info = ExtensionInfo(
                packageName = rem.pkg,
                label = rem.name,
                versionName = "1.1",
                versionCode = 1,
                sourceClassName = "Ext$index",
                apkPath = "/data/app/ext$index.apk",
            ),
            source = null,
        )
        return ExtensionItem.Installed(loaded, rem)
    }

    @Test
    fun updateAllInPrivateModeUsesBoundedConcurrencyAndLosesZeroItems() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val active = AtomicInteger(0)
            val peakActive = AtomicInteger(0)
            val completed = CopyOnWriteArrayList<String>()
            val remerges = AtomicInteger(0)

            val coordinator = ExtensionInstallCoordinator(
                scope = scope,
                modeProvider = { ExtensionInstallerMode.PRIVATE },
                repoResolver = { officialRepo },
                isOfficialRepo = { it == officialRepo.indexUrl },
                systemDownloader = { _, _ -> error("SYSTEM mode should not run") },
                privateInstaller = { entry, _, _, _, onState ->
                    val now = active.incrementAndGet()
                    peakActive.updateAndGet { prev -> maxOf(prev, now) }
                    onState(InstallState.Downloading(10, 100))
                    delay(40)
                    onState(InstallState.Verifying)
                    onState(InstallState.Installing)
                    active.decrementAndGet()
                    completed.add(entry.pkg)
                    Result.success(
                        ExtensionInfo(entry.pkg, entry.name, entry.versionName, entry.versionCode.toLong(), "S", "/exts/${entry.pkg}.ext", origin = ExtensionOrigin.PRIVATE),
                    )
                },
                onPrivateInstalled = { remerges.incrementAndGet() },
                onSystemInstallFinished = {},
                errorMapper = { (it.message ?: "err") to false },
                tofuDeclinedMessage = { "declined" },
                maxConcurrentDownloads = 2,
            )

            val updates = (1..6).map(::installedItem)
            coordinator.updateAll(updates)

            withTimeout(5_000) {
                coordinator.installStates.first { it.isEmpty() && completed.size == 6 }
            }

            assertEquals(6, completed.size)
            assertEquals(updates.map { it.packageName }.toSet(), completed.toSet())
            assertTrue("Expected bounded concurrency <= 2, saw ${peakActive.get()}", peakActive.get() <= 2)
            assertEquals(6, remerges.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun updateAllInSystemModeQueuesFifoAndDequeuesOnlyAfterCompletion() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val refreshes = AtomicInteger(0)
            val coordinator = ExtensionInstallCoordinator(
                scope = scope,
                modeProvider = { ExtensionInstallerMode.SYSTEM },
                repoResolver = { officialRepo },
                isOfficialRepo = { it == officialRepo.indexUrl },
                systemDownloader = { entry, _ ->
                    delay(15)
                    Result.success(File(temp.root, "${entry.pkg}.apk"))
                },
                privateInstaller = { _, _, _, _, _ -> error("PRIVATE mode should not run") },
                onPrivateInstalled = {},
                onSystemInstallFinished = { refreshes.incrementAndGet() },
                errorMapper = { (it.message ?: "err") to false },
                tofuDeclinedMessage = { "declined" },
                maxConcurrentDownloads = 2,
            )

            val updates = (1..5).map(::installedItem)
            coordinator.updateAll(updates)

            // Wait for all 5 downloads to finish so all 5 APKs sit in the coordinator's FIFO queue.
            withTimeout(5_000) {
                coordinator.installStates.first { it.isEmpty() }
            }

            val claimed = mutableListOf<File>()
            repeat(5) {
                val head = withTimeout(5_000) { coordinator.pendingSystemInstall.first { it != null }!! }
                assertTrue("First claim for ${head.name} must succeed", coordinator.claimPendingSystemInstall(head))
                // While active, pendingSystemInstall clears so Activity recreation cannot double-launch.
                assertNull(coordinator.pendingSystemInstall.value)
                assertFalse("Duplicate claim while active must fail", coordinator.claimPendingSystemInstall(head))
                claimed.add(head)
                coordinator.onSystemInstallResult()
            }

            assertNull("Queue must be empty after all 5 completions", coordinator.pendingSystemInstall.value)
            assertEquals(5, claimed.size)
            assertEquals(
                updates.map { "${it.packageName}.apk" }.toSet(),
                claimed.map { it.name }.toSet(),
            )
            withTimeout(5_000) {
                while (refreshes.get() < 5) delay(10)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun customRepoEntryWithoutSha256FallsBackToSystemInstaller() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = ExtensionInstallCoordinator(
                scope = scope,
                modeProvider = { ExtensionInstallerMode.PRIVATE },
                repoResolver = { customRepo },
                isOfficialRepo = { it == officialRepo.indexUrl },
                systemDownloader = { entry, _ -> Result.success(File(temp.root, "${entry.pkg}.apk")) },
                privateInstaller = { _, _, _, _, _ -> error("Must fall back to system installer when custom repo omits sha256") },
                onPrivateInstalled = {},
                onSystemInstallFinished = {},
                errorMapper = { (it.message ?: "err") to false },
                tofuDeclinedMessage = { "declined" },
            )

            val entryNoSha = remote(1, sha256 = null)
            coordinator.install(entryNoSha, repo = customRepo)

            val file = withTimeout(5_000) { coordinator.pendingSystemInstall.first { it != null }!! }
            assertEquals("${entryNoSha.pkg}.apk", file.name)
            assertTrue(coordinator.claimPendingSystemInstall(file))
            coordinator.onSystemInstallResult()
            assertNull(coordinator.pendingSystemInstall.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tofuPromptRetriesWithApprovalAndDeclineSurfacesFallbackError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val installedPkgs = CopyOnWriteArrayList<String>()
            val coordinator = ExtensionInstallCoordinator(
                scope = scope,
                modeProvider = { ExtensionInstallerMode.PRIVATE },
                repoResolver = { customRepo },
                isOfficialRepo = { it == officialRepo.indexUrl },
                systemDownloader = { _, _ -> error("unused") },
                privateInstaller = { entry, _, _, tofuApproved, _ ->
                    if (!tofuApproved) {
                        Result.failure(
                            ExtensionInstallException(
                                ExtensionInstallFailureReason.TOFU_REQUIRED,
                                "confirm",
                                signerFingerprint = "11:22:33:44:55:66:77:88",
                            ),
                        )
                    } else {
                        installedPkgs.add(entry.pkg)
                        Result.success(
                            ExtensionInfo(entry.pkg, entry.name, entry.versionName, entry.versionCode.toLong(), "S", "/exts/${entry.pkg}.ext", origin = ExtensionOrigin.PRIVATE),
                        )
                    }
                },
                onPrivateInstalled = {},
                onSystemInstallFinished = {},
                errorMapper = { (it.message ?: "err") to false },
                tofuDeclinedMessage = { "Signer not trusted" },
            )

            val ext1 = remote(1)
            coordinator.install(ext1, repo = customRepo)
            val req1 = withTimeout(5_000) { coordinator.pendingTofu.first { it != null } }
            assertNotNull(req1)
            assertEquals("11:22:33:44:55:66:77:88", req1!!.signerFingerprint)

            coordinator.approveTofu()
            withTimeout(5_000) {
                coordinator.installStates.first { ext1.pkg !in it && ext1.pkg in installedPkgs }
            }
            assertNull(coordinator.pendingTofu.value)

            val ext2 = remote(2)
            coordinator.install(ext2, repo = customRepo)
            withTimeout(5_000) { coordinator.pendingTofu.first { it?.entry?.pkg == ext2.pkg } }
            coordinator.declineTofu()

            val err = withTimeout(5_000) {
                coordinator.installStates.first { it[ext2.pkg] is InstallState.Error }[ext2.pkg] as InstallState.Error
            }
            assertEquals("Signer not trusted", err.message)
            assertTrue(err.canFallbackToSystem)
        } finally {
            scope.cancel()
        }
    }
}
