package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Unit tests for [HttpAccountRemote] and [exportAccount]. */
class HttpAccountRemoteTest {
    private class Wire : SyncTransport {
        val requests = ArrayList<SyncHttpRequest>()
        private val answers = ArrayDeque<() -> SyncHttpResponse>()

        fun answer(body: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            answers.addLast { SyncHttpResponse(status, body, headers) }

        fun fail(failure: IOException) = answers.addLast { throw failure }

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            requests += request
            return answers.removeFirst()()
        }
    }

    private fun failure(block: suspend () -> Unit): SyncRemoteException = try {
        runBlocking { block() }
        throw AssertionError("No failure")
    } catch (failure: SyncRemoteException) {
        failure
    }

    @Test fun existingAccountConstructorsAndCopyKeepTheirJvmSignatures() {
        val usage = AccountUsage(1, 2, 3, 4, 5)
        val short = AccountSummary(AccountStatus.ACTIVE, "now", usage)
        val full = AccountSummary(AccountStatus.ACTIVE, "now", usage, true, 10L, 20L)
        assertNull(short.entitledDevices)
        assertNull(full.entitledDevices)
        val type = AccountSummary::class.java
        val old = arrayOf(AccountStatus::class.java, String::class.java, AccountUsage::class.java,
            Boolean::class.javaObjectType, Long::class.javaObjectType, Long::class.javaObjectType)
        assertEquals(full, type.getConstructor(*old).newInstance(AccountStatus.ACTIVE, "now", usage, true, 10L, 20L))
        val defaults = type.constructors.single { it.parameterCount == 8 && it.isSynthetic }
        assertEquals(short, defaults.newInstance(AccountStatus.ACTIVE, "now", usage, null, null, null, 56, null))
        val paused = full.copy(entitledDevices = 0L)
        val oldCopy = type.declaredMethods.single { it.name == "copy\$default" && it.parameterCount == 9 }
        assertEquals(paused, oldCopy.invoke(null, paused, null, null, null, null, null, null, 63, null))
    }

    @Test fun getAccountParsesActiveDeletingAndUnknownStatuses() = runBlocking {
        val wire = Wire()
        val remote = HttpAccountRemote("https://sync.example/", { "id-tok" }, wire)
        wire.answer(
            """{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","usage":{"novels":12,"chapterStates":345,"categories":4,"sources":2,"devices":3}}}""",
        )
        assertEquals(
            AccountSummary(
                status = AccountStatus.ACTIVE,
                createdAt = "2026-12-15T08:49:34.029Z",
                usage = AccountUsage(novels = 12, chapterStates = 345, categories = 4, sources = 2, devices = 3),
            ),
            remote.getAccount(),
        )
        val req = wire.requests.single()
        assertEquals("GET", req.method)
        assertEquals("https://sync.example/v1/account", req.url)
        assertEquals(
            mapOf(
                "authorization" to "Bearer id-tok",
                "crucible-version" to HttpSyncRemote.API_VERSION,
                "accept" to "application/json",
            ),
            req.headers,
        )

        wire.answer(
            """{"account":{"status":"deleting","createdAt":"2026-12-15T08:49:34.029Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0}}}""",
        )
        assertEquals(AccountStatus.DELETING, remote.getAccount().status)

        wire.answer(
            """{"account":{"status":"suspended_future_state","createdAt":"2026-12-15T08:49:34.029Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0,"repos":7}}}""",
        )
        val withRepos = remote.getAccount()
        assertEquals(AccountStatus.UNKNOWN, withRepos.status)
        assertEquals(7L, withRepos.usage.repos)
        assertNull(withRepos.currentPeriodEnd)
        assertFalse(withRepos.isTrial)
        assertNull(withRepos.trialEndsAt)

        wire.answer(
            """{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","plan":"plus","billingStatus":"trialing","currentPeriodEnd":"2027-01-14T04:26:00Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0}}}""",
        )
        val trialing = remote.getAccount()
        assertEquals("plus", trialing.plan)
        assertEquals("trialing", trialing.billingStatus)
        assertEquals("2027-01-14T04:26:00Z", trialing.currentPeriodEnd)
        assertTrue(trialing.isTrial)
        assertEquals("2027-01-14T04:26:00Z", trialing.trialEndsAt)

        wire.answer(
            """{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","plan":"free","billingStatus":"trialing","currentPeriodEnd":"2027-01-14T04:26:00Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0}}}""",
        )
        val freeTrial = remote.getAccount()
        assertFalse(freeTrial.isTrial)
        assertNull(freeTrial.trialEndsAt)

        wire.answer(
            """{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","plan":"plus","billingStatus":"active","currentPeriodEnd":"2027-01-14T04:26:00Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0}}}""",
        )
        val activePaid = remote.getAccount()
        assertEquals("2027-01-14T04:26:00Z", activePaid.currentPeriodEnd)
        assertFalse(activePaid.isTrial)
        assertNull(activePaid.trialEndsAt)

        // Malformed or non-string currentPeriodEnd does not break account parsing.
        wire.answer(
            """{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","billingStatus":"trialing","currentPeriodEnd":12345,"usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":0}}}""",
        )
        val badDate = remote.getAccount()
        assertTrue(badDate.isTrial)
        assertNull(badDate.currentPeriodEnd)
        assertNull(badDate.trialEndsAt)
    }

    @Test fun listAllExtensionsCombinesSingleKindPagesAndFailsClosedOnCyclesOrPartialReads() = runBlocking {
        val wire = Wire()
        val remote = HttpAccountRemote("https://sync.example/", { "id-tok" }, wire)
        val hlc = """{"wallMillis":1798156800000,"counter":1,"deviceId":"$DEVICE"}"""
        val repo = """{"repoId":"rep_bowt24kcltoivpdkqkxubj5ho3","added":true,"seq":1,"hlc":$hlc}"""
        val source = """{"sourceId":"1274264049194160859","packageName":"io.grimoire.extension.en.royalroad","installed":true,"repoId":"official","seq":2,"hlc":$hlc}"""
        val first = """{"repos":[$repo],"sources":[],"hasHiddenContent":false,"nextToken":"one"}"""
        wire.answer(first)
        wire.answer("""{"repos":[],"sources":[$source],"nextToken":"two"}""")
        wire.answer("""{"repos":[],"sources":[],"hasHiddenContent":false}""")
        val all = remote.listAllExtensions()
        assertEquals(1, all.repos.size)
        assertEquals(1, all.sources.size)
        assertTrue(all.hasHiddenContent)
        assertNull(all.nextToken)
        wire.answer(first)
        wire.answer(first)
        assertEquals(RemoteFailure.INVALID, failure { remote.listAllExtensions() }.failure)
        wire.answer(first)
        wire.fail(IOException("offline"))
        assertEquals(RemoteFailure.UNAVAILABLE, failure { remote.listAllExtensions() }.failure)
    }

    @Test fun listExtensionsPaginatesAndParsesReposSourcesAndHiddenFlag() = runBlocking {
        val wire = Wire()
        val remote = HttpAccountRemote("https://sync.example/", { "id-tok" }, wire)
        val repoId = "rep_bowt24kcltoivpdkqkxubj5ho3"
        val sourceId = "1274264049194160859"
        val hlc = """{"wallMillis":1798156800000,"counter":1,"deviceId":"$DEVICE"}"""
        wire.answer(
            """
            {
              "repos": [
                {"repoId": "$repoId", "added": true, "name": "Alice", "android": {"indexUrl": "https://github.com/alice/my-exts/releases/download/latest/index.json"}, "seq": 1, "hlc": $hlc}
              ],
              "sources": [
                {"sourceId": "$sourceId", "packageName": "io.grimoire.extension.en.royalroad", "installed": true, "repoId": "official", "name": "Royal Road", "lang": "en", "seq": 2, "hlc": $hlc}
              ],
              "hasHiddenContent": true,
              "nextToken": "ext.p1+a/b"
            }
            """,
        )
        val page1 = remote.listExtensions()
        assertEquals("GET", wire.requests.last().method)
        assertEquals("https://sync.example/v1/extensions", wire.requests.last().url)
        assertTrue(page1.hasHiddenContent)
        assertEquals("ext.p1+a/b", page1.nextToken)
        assertEquals(1, page1.repos.size)
        assertEquals(repoId, page1.repos.single().repoId)
        assertEquals(1, page1.sources.size)
        assertEquals(sourceId, page1.sources.single().sourceId)

        wire.answer("""{"repos":[],"sources":[],"hasHiddenContent":false}""")
        val page2 = remote.listExtensions(page1.nextToken)
        assertEquals("https://sync.example/v1/extensions?nextToken=ext.p1%2Ba%2Fb", wire.requests.last().url)
        assertTrue(page2.repos.isEmpty())
        assertTrue(page2.sources.isEmpty())
        assertFalse(page2.hasHiddenContent)
        assertNull(page2.nextToken)

        // Missing hasHiddenContent fails closed (true).
        wire.answer("""{"repos":[],"sources":[]}""")
        val page3 = remote.listExtensions()
        assertTrue("Absent hasHiddenContent must fail closed to true", page3.hasHiddenContent)
    }

    @Test fun exportAccountIncludesReposAndSourcesDeterministically() = runBlocking {
        val hlc = Hlc(1_798_156_800_000, 1, DEVICE)
        val repo = SyncRecord.Repo(
            "rep_bowt24kcltoivpdkqkxubj5ho3", true, "Alice",
            AndroidRepoTarget("https://github.com/alice/my-exts/releases/download/latest/index.json"),
            DesktopRepoTarget("https://github.com/alice/my-exts/releases/download/latest/jar-index.json", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            1, hlc,
        )
        val source = SyncRecord.Source(
            "1274264049194160859", "io.grimoire.extension.en.royalroad", true, 2, hlc, "official", "Royal Road", "en",
        )
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                PullResponse(listOf(source, repo), "c1.1.2", upToDate = true, serverTime = 1_798_156_800_000)
        }
        val exported = exportAccount(remote, DEVICE)
        assertEquals(listOf(repo), exported.repos)
        assertEquals(listOf(source), exported.sources)
        val compact = exported.toJson(pretty = false)
        assertTrue("\"repos\":[{\"repoId\":\"rep_bowt24kcltoivpdkqkxubj5ho3\"" in compact)
        assertTrue("\"sources\":[{\"sourceId\":\"1274264049194160859\"" in compact)
    }

    @Test fun listDevicesParsesPagesAndUnknownPlatformsForwardCompatibly() = runBlocking {
        val wire = Wire()
        val remote = HttpAccountRemote("https://sync.example", { "id-tok" }, wire)
        wire.answer(
            """{"devices":[{"id":"$DEVICE","platform":"android","displayName":"Pixel 9","appVersion":"1.0.0","lastPushAt":"2026-12-15T08:49:34.072Z","lastPullAt":"2026-12-15T08:49:34.121Z","createdAt":"2026-12-15T08:49:34.040Z"},{"id":"dev_future","platform":"ios_future","appVersion":"2.0.0","createdAt":"2026-12-15T08:49:35.000Z"}],"nextToken":"p1.a+b/c"}""",
        )
        val page1 = remote.listDevices(maxResults = 999)
        assertEquals("https://sync.example/v1/devices?maxResults=100", wire.requests.last().url)
        assertEquals("p1.a+b/c", page1.nextToken)
        assertEquals(
            listOf(
                RegisteredDevice(
                    id = DEVICE,
                    platform = SyncDevice.Platform.ANDROID,
                    appVersion = "1.0.0",
                    displayName = "Pixel 9",
                    createdAt = "2026-12-15T08:49:34.040Z",
                    lastPushAt = "2026-12-15T08:49:34.072Z",
                    lastPullAt = "2026-12-15T08:49:34.121Z",
                ),
                RegisteredDevice(
                    id = "dev_future",
                    platform = null,
                    appVersion = "2.0.0",
                    displayName = null,
                    createdAt = "2026-12-15T08:49:35.000Z",
                ),
            ),
            page1.devices,
        )

        wire.answer("""{"devices":[]}""")
        val page2 = remote.listDevices(nextToken = page1.nextToken, maxResults = 0)
        assertEquals("https://sync.example/v1/devices?maxResults=1&nextToken=p1.a%2Bb%2Fc", wire.requests.last().url)
        assertTrue(page2.devices.isEmpty())
        assertNull(page2.nextToken)
    }

    @Test fun deleteDeviceAndDeleteAccountAccept2xxAndMapErrors() = runBlocking {
        val wire = Wire()
        val remote = HttpAccountRemote("https://sync.example", { "id-tok" }, wire)
        wire.answer("", status = 204)
        remote.deleteDevice(DEVICE)
        assertEquals("DELETE", wire.requests.last().method)
        assertEquals("https://sync.example/v1/devices/$DEVICE", wire.requests.last().url)

        // DELETE /v1/account accepts 200, 202, 204 (idempotent).
        for (status in listOf(200, 202, 204)) {
            wire.answer(if (status == 204) "" else """{"status":"deleting"}""", status = status)
            remote.deleteAccount()
            assertEquals("DELETE", wire.requests.last().method)
            assertEquals("https://sync.example/v1/account", wire.requests.last().url)
        }

        // AccessDeniedException account_deleting & account_not_provisioned on account endpoints.
        wire.answer("""{"message":"Deleting.","reason":"account_deleting","__type":"AccessDeniedException"}""", status = 403)
        assertEquals(RemoteFailure.ACCOUNT_DELETING, failure { remote.getAccount() }.failure)

        wire.answer("""{"message":"Not provisioned.","reason":"account_not_provisioned","__type":"AccessDeniedException"}""", status = 403)
        assertEquals(RemoteFailure.ACCOUNT_NOT_PROVISIONED, failure { remote.listDevices() }.failure)
    }

    @Test fun accountRemoteEnforcesEndpointSecurityAndOneShotRefresh() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            HttpAccountRemote("http://sync.example", { "tok" }, Wire())
        }

        val wire = Wire()
        wire.answer("""{"message":"Sign in.","reason":"unauthenticated","__type":"AccessDeniedException"}""", status = 403)
        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-15T08:49:34.029Z","usage":{"novels":0,"chapterStates":0,"categories":0,"sources":0,"devices":1}}}""")
        val calls = ArrayList<Boolean>()
        val session = SyncSession("sub-1", "https://sync.example") { force ->
            calls += force
            if (force) "fresh" else "stale"
        }
        val remote = HttpAccountRemote(session, wire)
        assertEquals(1L, remote.getAccount().usage.devices)
        assertEquals(listOf(false, true), calls)
        assertEquals(listOf("Bearer stale", "Bearer fresh"), wire.requests.map { it.headers["authorization"] })
    }

    @Test fun exportAccountPaginatesDeduplicatesAppliesDeletionsAndIsDeterministic() = runBlocking {
        val hlc1 = Hlc(1_700_000_000_000, 1, DEVICE)
        val hlc2 = Hlc(1_700_000_000_001, 2, DEVICE)
        val catA = SyncRecord.Category("cat_a", "Alpha", 1, false, 1, hlc1)
        val catB = SyncRecord.Category("cat_b", "Beta", 2, true, 2, hlc1)
        val catDeleted = SyncRecord.Category("cat_gone", "Gone", 3, false, 3, hlc1)
        val novelA = SyncRecord.Novel("nvl_a", 10, "/n/a", true, 1, NovelSnapshot("A", "Auth"), NovelOverrides(title = "Mine"), "cat_a", 9, 4, hlc1)
        val novelB = SyncRecord.Novel("nvl_b", 10, "/n/b", true, 2, NovelSnapshot("B"), null, null, null, 5, hlc2)
        val chapA1 = SyncRecord.ChapterState("chp_1", "nvl_a", "/c/1", true, 1_700_000_000_000, ChapterProgress(1.0, "end"), 6, hlc1, "One", 1.5)
        val chapA2 = SyncRecord.ChapterState("chp_2", "nvl_a", "/c/2", false, null, null, 7, hlc2)
        val other = SyncRecord.Other(RecordRef(RecordKind.SOURCE, "10"), 8, hlc2)
        val resumeA = SyncRecord.Resume("nvl_a", "chp_1", "end", 10, hlc2, "One", 1.5)
        val resumeB = SyncRecord.Resume("nvl_b", "chp_9", null, 11, hlc2)
        val deleted = SyncRecord.Deleted(catDeleted.ref, 9, hlc2)

        // Two remotes returning the exact same final state in opposite order across pages.
        val remote1 = object : SyncRemote {
            var pulls = 0
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                pulls++
                return when (cursor) {
                    null -> PullResponse(listOf(chapA2, resumeB, novelB, catDeleted, catB, other), "c1", upToDate = false, serverTime = 1_797_298_066_000)
                    "c1" -> PullResponse(listOf(novelA, catA, chapA1, resumeA, deleted), "c2", upToDate = true, serverTime = 1_797_298_066_500)
                    else -> error("unexpected cursor $cursor")
                }
            }
        }
        val remote2 = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                PullResponse(listOf(catA, novelA, resumeA, chapA1, catB, novelB, chapA2, resumeB), "c2", upToDate = true, serverTime = 1_797_298_066_500)
        }

        val export1 = exportAccount(remote1, DEVICE, pageSize = 5)
        val export2 = exportAccount(remote2, DEVICE, pageSize = 500)
        assertEquals(2, remote1.pulls)
        assertEquals(AccountExport.FORMAT_VERSION, export1.formatVersion)
        assertEquals("2026-12-15T01:27:46.500Z", export1.exportedAt)
        assertEquals(listOf(catA, catB), export1.categories)
        assertEquals(listOf(novelA, novelB), export1.novels)
        assertEquals(listOf(chapA1, chapA2), export1.chapterStates)
        assertEquals(listOf(resumeA, resumeB), export1.resumes)
        assertEquals(8, export1.records.size)
        assertEquals(export1, export2)
        // Byte-for-byte deterministic JSON across different page/record arrival orders.
        assertEquals(export1.toJson(pretty = true), export2.toJson(pretty = true))
        assertEquals(export1.toJson(pretty = false), export2.toJson(pretty = false))

        // Verify valid JSON structure.
        val parsed = Json.parseToJsonElement(export1.toJson())
        assertTrue("formatVersion" in parsed.toString())
        assertTrue("exportedAt" in parsed.toString())
        assertTrue("chapterStates" in parsed.toString())
        assertTrue("\"chapterTitle\":\"One\",\"chapterNumber\":1.5" in parsed.toString())
        assertTrue("\"resumes\":[{\"novelId\":\"nvl_a\",\"chapterId\":\"chp_1\"" in parsed.toString())
    }

    @Test fun exportAccountRestartsOnceOnCursorExpiredAndStopsOnSecondExpiryOrStalledPull() = runBlocking {
        val hlc = Hlc(1_700_000_000_000, 1, DEVICE)
        val staleCat = SyncRecord.Category("cat_stale", "Stale", 1, false, 1, hlc)
        val freshCat = SyncRecord.Category("cat_fresh", "Fresh", 1, false, 2, hlc)

        // First pass returns staleCat then expires on cursor "c1"; restart from null discards staleCat.
        var expiredOnce = false
        val recoveringRemote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse = when {
                cursor == null && !expiredOnce -> PullResponse(listOf(staleCat), "c1", upToDate = false, serverTime = 1_797_298_066_000)
                cursor == "c1" && !expiredOnce -> {
                    expiredOnce = true
                    throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                }
                cursor == null && expiredOnce -> PullResponse(listOf(freshCat), "c2", upToDate = true, serverTime = 1_797_298_066_500)
                else -> error("unexpected cursor $cursor")
            }
        }
        val recovered = exportAccount(recoveringRemote, DEVICE, pageSize = 10)
        assertTrue(expiredOnce)
        assertEquals(listOf(freshCat), recovered.categories)

        // A second CURSOR_EXPIRED is rethrown instead of looping forever.
        val alwaysExpiring = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                if (cursor == null) PullResponse(listOf(staleCat), "c1", upToDate = false, serverTime = 1_797_298_066_000)
                else throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
        }
        assertEquals(RemoteFailure.CURSOR_EXPIRED, failure { exportAccount(alwaysExpiring, DEVICE) }.failure)

        // A pull that makes no progress throws INVALID.
        val stalled = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = error("unused")
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                if (cursor == null) PullResponse(emptyList(), "c1", upToDate = false, serverTime = 1_797_298_066_000)
                else PullResponse(emptyList(), "c1", upToDate = false, serverTime = 1_797_298_066_000)
        }
        assertEquals(RemoteFailure.INVALID, failure { exportAccount(stalled, DEVICE) }.failure)
    }

    private companion object {
        val DEVICE = "dev_" + "a".repeat(26)
    }
}
