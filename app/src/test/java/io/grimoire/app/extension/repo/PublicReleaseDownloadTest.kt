package io.grimoire.app.extension.repo

import io.grimoire.app.auth.github.GitHubAccount
import io.grimoire.app.auth.github.GitHubAuthInterceptor
import io.grimoire.app.auth.github.GitHubAuthStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicReleaseDownloadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val base = "https://github.com/owner/repo/releases/download/latest"
    private val api = "https://api.github.com/repos/owner/repo/releases"
    private val index = """[{"name":"Source","pkg":"source.pkg","lang":"en","baseUrl":"https://source.test","versionCode":1,"versionName":"1","apk":"source.apk","url":"$base/source.apk","iconUrl":"$base/icon.png"}]"""
    private val release = """{"assets":[{"id":1,"name":"index.json"},{"id":2,"name":"source.apk"},{"id":3,"name":"icon.png"}]}"""

    private fun authenticatedStore() = GitHubAuthStore { error("in-memory test") }.apply {
        save(GitHubAccount("test-token", "reader", 42L))
    }

    private fun client(
        routes: Map<String, Pair<Int, String>>,
        requests: MutableList<String>,
        store: GitHubAuthStore? = null,
    ) = OkHttpClient.Builder().apply {
        if (store != null) addInterceptor(GitHubAuthInterceptor(store))
    }.addInterceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        requests.add(url)
        if (store != null) assertEquals("Bearer test-token", request.header("Authorization"))
        val (code, body) = routes[url] ?: error("Unexpected request: $url")
        if (url.contains("/releases/assets/")) {
            assertEquals("application/octet-stream", request.header("Accept"))
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("test").body(body.toResponseBody()).build()
    }.build()

    @Test fun publicIndexKeepsDirectUrlsAndCachesThem() = runBlocking {
        val requests = mutableListOf<String>()
        val fetcher = ExtensionIndexFetcher(temporary.newFolder(), client(
            mapOf("$base/index.json" to (200 to index)), requests,
        ))
        val entry = fetcher.fetch("$base/index.json").getOrThrow().single()
        assertEquals("$base/source.apk", entry.url)
        assertEquals("$base/icon.png", entry.iconUrl)
        assertEquals(listOf("$base/index.json"), requests)
        assertEquals(listOf(entry), fetcher.loadCached("$base/index.json"))
    }

    @Test fun privateIndexFallsBackToApiAndRewritesAssets() = runBlocking {
        for (status in listOf(401, 404)) {
            val requests = mutableListOf<String>()
            val store = authenticatedStore()
            val fetcher = ExtensionIndexFetcher(temporary.newFolder(), client(mapOf(
                "$base/index.json" to (status to ""),
                "$api/tags/latest" to (200 to release),
                "$api/assets/1" to (200 to index),
            ), requests, store))
            val entry = fetcher.fetch("$base/index.json").getOrThrow().single()
            assertEquals("$api/assets/2", entry.url)
            assertEquals("$api/assets/3", entry.iconUrl)
            assertEquals(listOf("$base/index.json", "$api/tags/latest", "$api/assets/1"), requests)
            assertEquals("test-token", store.currentToken())
        }
    }

    @Test fun publicApkDownloadsWithoutApiLookupAndChecksHash() = runBlocking {
        val requests = mutableListOf<String>()
        val installer = ExtensionInstaller(temporary.newFolder(), client(
            mapOf("$base/source.apk" to (200 to "abc")), requests,
        )) { "HTTP $it" }
        val file = installer.download("$base/source.apk", "source.pkg",
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        ).getOrThrow()
        assertEquals("abc", file.readText())
        assertEquals(listOf("$base/source.apk"), requests)
        assertTrue(installer.download("$base/source.apk", "source.pkg", "wrong")
            .exceptionOrNull() is HashMismatchException)
        assertFalse(file.exists())
    }

    @Test fun privateApkFallsBackToApi() = runBlocking {
        for (status in listOf(401, 404)) {
            val requests = mutableListOf<String>()
            val store = authenticatedStore()
            val installer = ExtensionInstaller(temporary.newFolder(), client(mapOf(
                "$base/source.apk" to (status to ""),
                "$api/tags/latest" to (200 to release),
                "$api/assets/2" to (200 to "apk bytes"),
            ), requests, store)) { "HTTP $it" }
            assertEquals("apk bytes", installer.download("$base/source.apk", "source.pkg")
                .getOrThrow().readText())
            assertEquals(listOf("$base/source.apk", "$api/tags/latest", "$api/assets/2"), requests)
            assertEquals("test-token", store.currentToken())
        }
    }

    @Test fun unauthorizedApiRequestsStillClearToken() {
        for (url in listOf("https://api.github.com/user", "$api/assets/2")) {
            val store = authenticatedStore()
            val http = client(mapOf(url to (401 to "")), mutableListOf(), store)
            http.newCall(Request.Builder().url(url).build()).execute().use {
                assertEquals(401, it.code)
            }
            assertNull(store.currentToken())
        }
    }

    @Test fun serverAndThrottleFailuresDoNotTriggerApiFallback() = runBlocking {
        for (status in listOf(403, 429, 500)) {
            val requests = mutableListOf<String>()
            val http = client(mapOf("$base/index.json" to (status to ""),
                "$base/source.apk" to (status to "")), requests)
            assertTrue(ExtensionIndexFetcher(temporary.newFolder(), http)
                .fetch("$base/index.json").isFailure)
            assertTrue(ExtensionInstaller(temporary.newFolder(), http) { "HTTP $it" }
                .download("$base/source.apk", "source.pkg").isFailure)
            assertEquals(listOf("$base/index.json", "$base/source.apk"), requests)
        }
    }

    @Test fun downloadToStagingTargetComputesHashAndEnforcesSizeCap() = runBlocking {
        val requests = mutableListOf<String>()
        val installer = ExtensionInstaller(temporary.newFolder(), client(
            mapOf("$base/source.apk" to (200 to "abcdef")), requests,
        )) { "HTTP $it" }

        val stagingDir = temporary.newFolder("staging")
        val target = java.io.File(stagingDir, "source.pkg-1.part")
        val downloaded = installer.downloadToFile(
            apkUrl = "$base/source.apk",
            targetFile = target,
            maxBytes = 10L,
        ).getOrThrow()
        assertEquals(target, downloaded.file)
        assertEquals(6L, downloaded.bytes)
        assertEquals("abcdef", target.readText())
        assertEquals(
            "bef57ec7f53a6d40beb640a780a639c83bc29ac8a9816f1fc6c5c6dcd93c4721",
            downloaded.sha256,
        )

        val oversizedTarget = java.io.File(stagingDir, "source.pkg-2.part")
        val failure = installer.downloadToFile(
            apkUrl = "$base/source.apk",
            targetFile = oversizedTarget,
            maxBytes = 4L,
        ).exceptionOrNull()
        assertTrue("Expected ApkTooLargeException, got $failure", failure is ApkTooLargeException)
        assertFalse("Oversized partial file must be deleted", oversizedTarget.exists())
    }

    @Test fun downloadToStagingEnforcesSizeCapWhenContentLengthIsUnknown() = runBlocking {
        val payload = "0123456789abcdef".toByteArray()
        val streamingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = object : okhttp3.ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength(): Long = -1L
                    override fun source(): okio.BufferedSource = okio.Buffer().write(payload)
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()
        val installer = ExtensionInstaller(temporary.newFolder(), streamingClient) { "HTTP $it" }
        val target = java.io.File(temporary.newFolder("stream-staging"), "stream.pkg.part")

        val failure = installer.downloadToFile(
            apkUrl = "$base/stream.apk",
            targetFile = target,
            maxBytes = 8L,
        ).exceptionOrNull()
        assertTrue("Expected ApkTooLargeException for unknown-length stream, got $failure", failure is ApkTooLargeException)
        assertFalse("Partial .part file must be deleted on streaming overflow", target.exists())
    }
}
