package io.grimoire.app.extension

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.privateext.PrivateExtensionInstaller
import io.grimoire.app.extension.privateext.PrivateExtensionStore
import io.grimoire.app.extension.repo.ExtensionInstaller
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal class MemoryTrust : TofuTrustStore {
    private val entries = mutableMapOf<Pair<String, String>, Set<String>>()
    override suspend fun trustedSigners(repoIndexUrl: String, pkg: String) = entries[repoIndexUrl to pkg]
    override suspend fun trust(repoIndexUrl: String, pkg: String, signers: Set<String>) {
        entries[repoIndexUrl to pkg] = signers
    }
    override suspend fun isAnyTrusted(pkg: String, signers: Set<String>) =
        entries.any { it.key.second == pkg && it.value.intersect(signers).isNotEmpty() }
    override suspend fun revoke(pkg: String) { entries.keys.removeAll { it.second == pkg } }
    override suspend fun revokeRepository(url: String) { entries.keys.removeAll { it.first == url } }
}

class PrivateInstallBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val repo = RepoEntity(1, "Example", "https://example.org/index.json")
    private val key = "f".repeat(64)
    private val trust = ExtensionTrust(MemoryTrust(), "official", "e".repeat(64), "1.5.0")
    private val payload = "downloaded bytes".toByteArray()
    private val entry = RemoteExtension(
        "Test", "com.example.extension", "en", "https://example.org", 1, "1", "test.apk",
        "https://example.org/test.apk", sha256 = MessageDigest.getInstance("SHA-256").digest(payload).toHexString(),
    )
    private val archive = ParsedExtensionArchive(
        entry.pkg, entry.name, "1", 1, true, "com.example.Source", "1.5", true, false, setOf(key),
    )
    private val store by lazy { PrivateExtensionStore(temp.newFolder()) }
    private var requests = 0
    private var allowed = true
    private var tamperDuringParse = false
    private val installer by lazy {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(payload.toResponseBody()).build()
        }.build()
        PrivateExtensionInstaller(
            ExtensionInstaller(temp.root, client) { "failed" }, store, trust,
            parse = { file ->
                if (tamperDuringParse) {
                    file.setWritable(true)
                    file.appendText("changed")
                    file.setReadOnly()
                }
                archive
            },
            installed = { null }, awaitReady = {}, refresh = { null },
        )
    }
    private suspend fun stage() = installer.stage(
        InstallSelection(entry, repo, false, false, InstallGuard { allowed }),
    ) {}

    @Test fun authorizationPrecedesTheFirstByte() = runBlocking {
        allowed = false
        assertTrue(runCatching { stage() }.exceptionOrNull() is StaleInstall)
        assertEquals(0, requests)
    }

    @Test fun inspectedBytesAreReadOnlyAndRecognizableAsApks() = runBlocking {
        val staged = stage()
        assertFalse(staged.file.canWrite())
        assertEquals("apk", staged.file.extension)
        assertFalse(trust.trustsKey(repo.indexUrl, key))
    }

    @Test fun changedDuringParsingCannotEnterAQuestion() = runBlocking {
        tamperDuringParse = true
        assertTrue(runCatching { stage() }.exceptionOrNull() is ExtensionInstallException)
    }

    @Test fun recheckReadsTheActualBytes() = runBlocking {
        val staged = stage()
        tamperDuringParse = true
        assertTrue(runCatching { installer.recheck(staged) }.exceptionOrNull() is ExtensionInstallException)
    }

    @Test fun commitChecksTheBytesAgainUnderThePackageLock() = runBlocking {
        val staged = stage()
        installer.recheck(staged)
        tamperDuringParse = true
        assertTrue(runCatching { installer.commit(staged, staged.group) }.exceptionOrNull() is ExtensionInstallException)
        assertFalse(store.extFile(entry.pkg).exists())
    }

    @Test fun commitChecksLivePermissionUnderThePackageLock() = runBlocking {
        val staged = stage()
        installer.recheck(staged)
        allowed = false
        assertTrue(runCatching { installer.commit(staged, staged.group) }.exceptionOrNull() is StaleInstall)
        assertFalse(store.extFile(entry.pkg).exists())
    }

    @Test fun commitRejectsAbsentOrUnrelatedApproval() = runBlocking {
        val staged = stage()
        for (decision in listOf(null, staged.group.copy(url = "other"), staged.group.copy(signer = "other"))) {
            val failure = runCatching { installer.commit(staged, decision) }.exceptionOrNull()
            assertTrue(failure is ExtensionInstallException)
            assertFalse(store.extFile(entry.pkg).exists())
        }
    }

    @Test fun confirmedGroupCanCommitBeforeRecordingItsKey() = runBlocking {
        val staged = stage()
        installer.commit(staged, staged.group)
        assertTrue(store.extFile(entry.pkg).isFile)
        assertFalse(trust.trustsKey(repo.indexUrl, key))
    }

    @Test fun stalledBodyIsCancelledWithoutWaitingForTheSocketTimeout() = runBlocking {
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val downloader = ExtensionInstaller(temp.root, client) { "failed" }
        ServerSocket(0).use { server ->
            server.soTimeout = 5000
            val target = temp.root.resolve("stalled.apk")
            val waiting = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                downloader.downloadToFile("http://127.0.0.1:${server.localPort}/file", target) { read, _ ->
                    if (read > 0L) waiting.complete(Unit)
                }
            }
            server.accept().use { connection ->
                connection.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nx".toByteArray())
                withTimeout(5000) { waiting.await() }
                withTimeout(2500) { job.cancelAndJoin() }
                assertFalse(target.exists())
            }
        }
    }
}
