package io.grimoire.app.extension

import io.grimoire.app.R
import io.grimoire.app.domain.auth.OfferInstallTrip
import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionInstallerMode
import io.grimoire.app.extension.repo.ExtensionItem
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.GitHubRateLimitException
import io.grimoire.app.extension.repo.HashMismatchException
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val returns = AtomicInteger()
    private var systemCopy: ExistingExtensionCopy? = ExistingExtensionCopy(2L, setOf("aa"))
    private val installed = CopyOnWriteArrayList<String>()
    private val active = AtomicInteger()
    private val peak = AtomicInteger()
    private var changedKey = false
    private var holdSecond = false
    private var rejectSecond = false
    private var beforeRecheck: suspend (StagedExtension) -> Unit = {}
    private var beforeCommit: (StagedExtension) -> Unit = {}
    private var onStage: suspend (InstallSelection) -> Unit = {}
    private var onTrusted: () -> Unit = {}
    private var afterCommit: () -> Unit = {}

    @org.junit.After fun stop() = scope.cancel()

    private val sourceLock = kotlinx.coroutines.sync.Mutex()

    private fun coordinator(system: Boolean = false) = ExtensionInstallCoordinator(
        scope, { if (system) ExtensionInstallerMode.SYSTEM else ExtensionInstallerMode.PRIVATE },
        { officialRepo }, { it == officialRepo.indexUrl },
        stage = { selection, _ ->
            onStage(selection)
            val now = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            delay(10)
            active.decrementAndGet()
            val entry = selection.entry
            if (entry == remote(2)) {
                if (holdSecond) kotlinx.coroutines.awaitCancellation()
                if (rejectSecond) throw ExtensionInstallException(ExtensionInstallFailureReason.PACKAGE_MISMATCH, "wrong")
            }
            val file = File(temp.root, entry.pkg).apply { writeText(entry.name) }
            StagedExtension(selection, file, file.sha256(), if (entry == remote(2)) "bb" else "aa")
        },
        recheck = { beforeRecheck(it); it.checkIdentity(if (changedKey) "cc" else it.signer) },
        trusted = { url, key -> onTrusted(); url == officialRepo.indexUrl || key in keys },
        approve = { _, key -> keys.add(key) },
        commit = { apk, _ -> beforeCommit(apk); installed.add(apk.entry.pkg); afterCommit() },
        systemCopy = { systemCopy },
        onSystemInstallFinished = { returns.incrementAndGet() },
        errorMapper = { it.toString() to false },
        lock = { sourceLock },
        offerTrip = object : OfferInstallTrip {
            override fun started() { trips += "started" }
            override fun ended() { trips += "ended" }
        },
    )

    private val trips = CopyOnWriteArrayList<String>()

    @Test fun onlyAnInstallerOpenedForAnOfferIsATripTheAppMadeItself() = runBlocking {
        val c = coordinator(true)
        suspend fun next() = withTimeout(5000) { c.pendingSystemInstall.first { it != null }!! }
        c.install(remote(1), officialRepo)
        assertTrue(c.handOff(next()) { })
        assertEquals(emptyList<String>(), trips.filter { it == "started" })
        c.onSystemInstallResult(false)
        trips.clear()

        c.installBatch(listOf(remote(3)), officialRepo, session = ExtensionInstallSession())
        assertTrue(c.handOff(next()) { assertEquals(listOf("started"), trips) })
        assertEquals(listOf("started"), trips)
        c.onSystemInstallResult(false)
        assertEquals(listOf("started", "ended"), trips)
        trips.clear()

        c.installBatch(listOf(remote(4)), officialRepo, session = ExtensionInstallSession())
        assertFalse(c.handOff(next()) { error("installer not found") })
        assertEquals(listOf("started", "ended"), trips)
    }

    @Test fun changedAuthorizationCannotStartDownloadOrApprovePendingPrompt() = runBlocking {
        val c = coordinator()
        val allowed = java.util.concurrent.atomic.AtomicBoolean(false)
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = allowed::get)
        withTimeout(5000) { c.installStates.first { it.isEmpty() } }
        assertEquals(0, peak.get())
        allowed.set(true)
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = allowed::get)
        val question = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        allowed.set(false)
        c.answer(question, true)
        withTimeout(5000) {
            c.installStates.first { it.isEmpty() }
            while (!temp.root.list().orEmpty().isEmpty()) delay(10)
        }
        assertTrue(keys.isEmpty())
        assertTrue(installed.isEmpty())
    }

    @Test fun signOutCancelsAnOpenQuestionAndOnlyItsOwnSystemQueue() = runBlocking {
        val c = coordinator(true)
        val account = ExtensionInstallSession()
        c.installBatch(listOf(remote(1)), officialRepo, session = account)
        val queued = withTimeout(5000) { c.pendingSystemInstall.first { it != null }!! }
        c.install(remote(2), officialRepo)
        withTimeout(5000) {
            c.installStates.first { it[remote(2).pkg] == InstallState.Installing }
        }
        c.installBatch(listOf(remote(3)), customRepo, session = account)
        val question = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        c.cancelSession(account)
        c.answer(question, true)
        assertNull(c.pendingTofu.value)
        assertFalse(queued.exists())
        assertTrue(keys.isEmpty())
        assertEquals(remote(2).pkg, c.pendingSystemInstall.value?.name)
        assertEquals(setOf(remote(2).pkg), c.installStates.value.keys)
        c.cancelRemaining()
        assertTrue(temp.root.list().orEmpty().isEmpty())
    }

    @Test fun staleAuthorizationDiscardsSystemHandoff() = runBlocking {
        val c = coordinator(true)
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        c.installBatch(listOf(remote(1)), officialRepo, isCurrent = allowed::get)
        val file = withTimeout(5000) { c.pendingSystemInstall.first { it != null }!! }
        allowed.set(false)
        assertFalse(c.handOff(file) { })
        assertFalse(file.exists())
        assertTrue(c.installStates.value.isEmpty())
    }

    @Test fun officialWithoutDigestNeverFallsBackToAndroid() = runBlocking {
        val c = coordinator()
        val system = CompletableDeferred<Boolean>()
        onStage = { system.complete(it.system) }
        c.install(remote(1, null), officialRepo)
        assertFalse(withTimeout(3000) { system.await() })
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertNull(c.pendingSystemInstall.value)
    }

    @Test fun revokedBetweenDownloadAndQuestionNeverPrompts() = runBlocking {
        val c = coordinator()
        var valid = true
        onTrusted = { valid = false }
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = { valid })
        withTimeout(2000) {
            while (c.installStates.value.isNotEmpty() && c.pendingTofu.value == null) delay(5)
        }
        assertNull(c.pendingTofu.value)
        assertTrue(c.installStates.value.isEmpty())
    }

    @Test fun revokedDuringRecheckDoesNotCommitOrTrust() = runBlocking {
        val c = coordinator()
        var valid = true
        beforeRecheck = { valid = false }
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = { valid })
        c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertTrue(keys.isEmpty())
        assertTrue(installed.isEmpty())
    }

    @Test fun revocationDuringCommitCannotSaveTrust() = runBlocking {
        val c = coordinator()
        var valid = true
        afterCommit = { valid = false }
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = { valid })
        c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertTrue(keys.isEmpty())
    }

    @Test fun failedPrivateCommitDoesNotSaveTrust() = runBlocking {
        val c = coordinator()
        beforeCommit = { error("disk full") }
        c.install(remote(1), customRepo)
        c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
        withTimeout(3000) { c.installStates.first { it.values.singleOrNull() is InstallState.Error } }
        assertTrue(keys.isEmpty())
    }

    @Test fun secondItemOfApprovedGroupCanBeTheFirstSuccessfulCommit() = runBlocking {
        val c = coordinator()
        beforeCommit = {
            check(keys.isEmpty())
            if (it.entry == remote(1)) error("disk full")
        }
        c.installBatch(listOf(remote(1), remote(3)), customRepo)
        val prompt = withTimeout(3000) { c.pendingTofu.first { it != null }!! }
        assertEquals(2, prompt.entries.size)
        c.answer(prompt, true)
        withTimeout(3000) { c.installStates.first { it.values.singleOrNull() is InstallState.Error } }
        assertEquals(listOf(remote(3).pkg), installed)
        assertEquals(setOf("aa"), keys)
    }

    @Test fun systemApprovalWaitsForConfirmedInstallAfterLaunchFailure() = runBlocking {
        val c = coordinator(true)
        c.installBatch(listOf(remote(1), remote(3)), customRepo)
        c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
        val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
        assertTrue(keys.isEmpty())
        assertFalse(c.handOff(file) { error("installer not found") })
        assertTrue(keys.isEmpty())
        val second = c.pendingSystemInstall.value!!
        assertTrue(c.handOff(second) { assertTrue(keys.isEmpty()) })
        assertTrue(keys.isEmpty())
        c.onSystemInstallResult(installed = true)
        withTimeout(3000) { while (returns.get() == 0) delay(10) }
        assertEquals(setOf("aa"), keys)
        assertFalse(second.exists())
    }

    @Test fun cancelledSystemInstallNeverAuthorizesAFuturePrivateInstall() = runBlocking {
        for (mode in listOf("system", "forced", "digestless")) {
            val c = coordinator(system = mode == "system")
            val item = if (mode == "digestless") remote(1, null) else remote(1)
            c.install(item, customRepo, forceSystem = mode == "forced")
            c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
            val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
            assertTrue(c.handOff(file) {})
            assertTrue(keys.isEmpty())
            val before = returns.get()
            c.onSystemInstallResult(installed = false)
            withTimeout(3000) { while (returns.get() == before) delay(10) }
            assertFalse(file.exists())
            assertTrue(keys.isEmpty())
            val next = coordinator()
            next.install(remote(3), customRepo)
            next.answer(withTimeout(3000) { next.pendingTofu.first { it != null }!! }, false)
            withTimeout(3000) { next.installStates.first { it.isEmpty() } }
            assertTrue(installed.isEmpty())
        }
    }

    @Test fun aSystemResultOwnsThePackageUntilItsConfirmationCommits() = runBlocking {
        val c = coordinator()
        val entry = remote(1)
        c.install(entry, officialRepo, forceSystem = true)
        val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
        assertTrue(c.handOff(file) {})
        sourceLock.lock()
        try {
            c.onSystemInstallResult(installed = true)
            assertFalse(file.exists())
            assertEquals(InstallState.Installing, c.installStates.value[entry.pkg])
            c.install(entry, officialRepo)
            assertEquals(InstallState.Installing, c.installStates.value[entry.pkg])
        } finally {
            sourceLock.unlock()
        }
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertTrue(installed.isEmpty())
        c.install(entry, officialRepo)
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertEquals(listOf(entry.pkg), installed)
    }

    @Test fun systemSuccessRequiresTheInstalledVersionCurrentKeyAndLiveAuthorization() = runBlocking {
        val rotated = ExistingExtensionCopy(2, setOf("aa", "bb"), currentSigner = "bb")
        for (copy in listOf(null, ExistingExtensionCopy(3, setOf("aa")), rotated, rotated.copy(currentSigner = null), systemCopy)) {
            val c = coordinator(true)
            val valid = java.util.concurrent.atomic.AtomicBoolean(true)
            c.installBatch(listOf(remote(1)), customRepo, isCurrent = valid::get)
            c.answer(withTimeout(3000) { c.pendingTofu.first { it != null }!! }, true)
            val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
            assertTrue(c.handOff(file) {})
            systemCopy = copy
            if (copy?.currentSigner == "aa" && copy.versionCode == 2L) valid.set(false)
            val before = returns.get()
            c.onSystemInstallResult(installed = true)
            withTimeout(3000) { while (returns.get() == before) delay(10) }
            assertTrue(keys.isEmpty())
        }
    }

    @Test fun cancellingClaimBeforeLaunchLeavesHeadAvailable() = runBlocking {
        val c = coordinator(true)
        c.install(remote(1), officialRepo)
        val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
        val entered = CompletableDeferred<Unit>()
        beforeRecheck = { entered.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        val claim = launch { c.handOff(file) { error("cancelled claim launched") } }
        entered.await()
        claim.cancelAndJoin()
        beforeRecheck = {}
        assertTrue(c.handOff(file) {})
        c.onSystemInstallResult(installed = false)
        assertTrue(c.installStates.value.isEmpty())
        assertFalse(file.exists())
    }

    @Test fun cancellationDuringHandoffDoesNotLeaveAnError() = runBlocking {
        val c = coordinator(true)
        val session = ExtensionInstallSession()
        c.installBatch(listOf(remote(1)), officialRepo, session = session)
        val file = withTimeout(3000) { c.pendingSystemInstall.first { it != null }!! }
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        beforeRecheck = { entered.complete(Unit); resume.await() }
        val claim = async { c.handOff(file) { error("stale launch") } }
        entered.await()
        c.cancelSession(session)
        resume.complete(Unit)
        assertFalse(claim.await())
        assertTrue(c.installStates.value.isEmpty())
        assertFalse(file.exists())
    }

    @Test fun oldFailureCannotEraseRetryWhileAnotherPromptWaits() = runBlocking {
        val c = coordinator(true)
        beforeRecheck = { if (it.entry == remote(1)) error("bad first file") }
        c.installBatch(listOf(remote(1), remote(2)), customRepo)
        val first = withTimeout(3000) { c.pendingTofu.first { it != null }!! }
        c.answer(first, true)
        val second = withTimeout(3000) { c.pendingTofu.first { it != null && it !== first }!! }
        val retryStarted = CompletableDeferred<Unit>()
        onStage = { retryStarted.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        c.install(remote(1), customRepo)
        withTimeout(3000) { retryStarted.await() }
        c.answer(second, false)
        withTimeout(3000) { c.installStates.first { remote(2).pkg !in it } }
        assertEquals(InstallState.Queued, c.installStates.value[remote(1).pkg])
    }

    @Test fun invalidationClosesTheTrustPromptWithoutWaitingForAnAnswer() = runBlocking {
        val c = coordinator()
        val permitted = MutableStateFlow(true)
        val live = object : InstallGuard {
            override fun invoke() = permitted.value
            override fun updates() = permitted.map { Unit }
        }
        c.installBatch(listOf(remote(1)), customRepo, isCurrent = live)
        val question = withTimeout(3000) { c.pendingTofu.first { it != null }!! }
        permitted.value = false
        withTimeout(3000) { c.installStates.first { it.isEmpty() } }
        assertNull(c.pendingTofu.value)
        c.answer(question, true)
        assertTrue(keys.isEmpty())
        assertTrue(temp.root.list().orEmpty().isEmpty())
    }

    @Test fun updateAllBoundsDownloadsAndCommitsEveryItem() = runBlocking {
        val c = coordinator()
        c.updateAll((1..6).map(::installedItem))
        withTimeout(5000) { c.installStates.first { it.isEmpty() } }
        assertEquals(6, installed.size)
        assertTrue(peak.get() in 1..2)
        assertTrue(temp.root.list().orEmpty().isEmpty())
    }

    @Test fun systemFifoIsClaimedOnceAndCancellingDeletesRemainder() = runBlocking {
        val c = coordinator(true)
        c.updateAll((1..5).map(::installedItem))
        val file = withTimeout(5000) { c.pendingSystemInstall.first { it != null }!! }
        assertEquals(remote(1).pkg, file.name)
        assertTrue(c.handOff(file) { })
        assertFalse(c.handOff(file) { })
        c.onSystemInstallResult(installed = false)
        assertEquals(remote(2).name, c.nextName.value)
        c.proceed()
        assertEquals(remote(2).pkg, c.pendingSystemInstall.value?.name)
        c.cancelRemaining()
        assertNull(c.pendingSystemInstall.value)
        assertTrue(temp.root.list().orEmpty().isEmpty())
    }

    @Test fun digestlessSystemFallbackStillAsksAndRechecksAtHandoff() = runBlocking {
        val c = coordinator()
        c.install(remote(1, null), customRepo)
        val request = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        assertNull(c.pendingSystemInstall.value)
        c.answer(request, true)
        val file = withTimeout(5000) { c.pendingSystemInstall.first { it != null }!! }
        file.writeText("changed")
        assertFalse(c.handOff(file) { })
        assertFalse(file.exists())
    }

    @Test fun stagesAllBeforeAskingAndRefusalSkipsOnlyThatKey() = runBlocking {
        val c = coordinator()
        c.installBatch((1..3).map { remote(it) }, customRepo)
        val first = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        assertEquals(3, temp.root.list()!!.size)
        assertEquals(listOf(remote(1), remote(3)), first.entries)
        c.answer(first, false)
        val second = withTimeout(5000) { c.pendingTofu.first { it != null && it !== first }!! }
        assertEquals(1, temp.root.list()!!.size)
        c.answer(first, false)
        c.answer(second, true)
        withTimeout(5000) { c.installStates.first { it.isEmpty() } }
        assertEquals(setOf("bb"), keys)
        assertEquals(listOf(remote(2).pkg), installed)
        assertTrue(temp.root.list().orEmpty().isEmpty())
    }

    @Test fun trustedKeyInstallsWithoutPromptAndRefusalDoesNotRollItBack() = runBlocking {
        keys.add("aa")
        val c = coordinator()
        c.installBatch((1..3).map { remote(it) }, customRepo)
        val request = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        assertEquals(listOf(remote(2)), request.entries)
        c.answer(request, false)
        withTimeout(5000) { c.installStates.first { it.isEmpty() } }
        assertEquals(listOf(remote(1).pkg, remote(3).pkg), installed)
        assertEquals(setOf("aa"), keys)
    }

    @Test fun changedBytesOrKeyCannotInheritApproval() = runBlocking {
        for (changeKey in listOf(false, true)) {
            val c = coordinator()
            c.install(remote(1), customRepo)
            val request = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
            changedKey = changeKey
            if (!changeKey) temp.root.listFiles()!!.single().writeText("changed")
            c.answer(request, true)
            withTimeout(5000) { c.installStates.first { it.values.singleOrNull() is InstallState.Error } }
            assertTrue(keys.isEmpty())
            assertTrue(installed.isEmpty())
        }
    }

    @Test fun interruptionDuringBatchBeforeQuestionCleansCompletedDownloads() = runBlocking {
        holdSecond = true
        val c = coordinator()
        c.installBatch(listOf(remote(1), remote(2)), customRepo)
        withTimeout(5000) { while (temp.root.list().orEmpty().isEmpty()) delay(5) }
        assertNull(c.pendingTofu.value)
        scope.cancel()
        withTimeout(5000) { while (temp.root.list().orEmpty().isNotEmpty()) delay(5) }
        assertTrue(keys.isEmpty())
    }

    @Test fun invalidFileDoesNotEnterQuestionOrStopOtherInstalls() = runBlocking {
        rejectSecond = true
        val c = coordinator()
        c.installBatch(listOf(remote(1), remote(2), remote(3)), customRepo)
        val request = withTimeout(5000) { c.pendingTofu.first { it != null }!! }
        assertEquals(listOf(remote(1), remote(3)), request.entries)
        c.answer(request, true)
        withTimeout(5000) { c.installStates.first { it.values.singleOrNull() is InstallState.Error } }
        assertEquals(listOf(remote(1).pkg, remote(3).pkg), installed)
        assertEquals(setOf("aa"), keys)
    }

    @Test fun interruptedQuestionDeletesStagingWithoutTrust() = runBlocking {
        val c = coordinator()
        c.installBatch((1..3).map { remote(it) }, customRepo)
        withTimeout(5000) { c.pendingTofu.first { it != null } }
        scope.cancel()
        withTimeout(5000) { c.installStates.first { it.isEmpty() } }
        assertTrue(temp.root.list().orEmpty().isEmpty())
        assertTrue(keys.isEmpty())
    }

    @Test
    fun `install errors say what to do and offer the Android installer only when it can help`() {
        fun message(reason: ExtensionInstallFailureReason) =
            ExtensionInstallCoordinator.installErrorMessageRes(ExtensionInstallException(reason, "internal detail"))

        assertEquals(R.string.extension_problem_damaged to false, message(ExtensionInstallFailureReason.CORRUPT_APK))
        assertEquals(R.string.extension_problem_tampered to false, message(ExtensionInstallFailureReason.SIGNER_MISMATCH))
        assertEquals(
            R.string.extension_problem_android_only to true,
            message(ExtensionInstallFailureReason.NATIVE_LIBS_NOT_ALLOWED),
        )
        assertEquals(
            R.string.extension_problem_update_app to false,
            message(ExtensionInstallFailureReason.API_INCOMPATIBLE),
        )
        assertEquals(
            R.string.extension_problem_damaged to false,
            ExtensionInstallCoordinator.installErrorMessageRes(HashMismatchException("expected", "actual")),
        )
        assertEquals(
            R.string.extensions_rate_limit_title to false,
            ExtensionInstallCoordinator.installErrorMessageRes(GitHubRateLimitException("60 per hour")),
        )
    }
}
