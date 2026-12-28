package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/**
 * What [HttpSyncRemote] sends and how it reads each answer. The answers are the
 * service's own, recorded from its local build; [SyncServiceTest] runs against it.
 */
class HttpSyncRemoteTest {
    private class Wire(var token: String? = "token") : SyncTransport {
        val requests = ArrayList<SyncHttpRequest>()
        private val answers = ArrayDeque<() -> SyncHttpResponse>()
        val remote = HttpSyncRemote("https://sync.example/", { token }, this)

        fun answer(body: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            answers.addLast { SyncHttpResponse(status, body, headers) }
        fun fail(failure: IOException) = answers.addLast { throw failure }

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            requests += request
            return answers.removeFirst()()
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun failure(block: suspend () -> Unit): SyncRemoteException = try {
        runBlocking { block() }
        throw AssertionError("No failure")
    } catch (failure: SyncRemoteException) {
        failure
    }

    private val stamp = Hlc(1_700_000_000_000, 3, DEVICE)
    private fun hlc(counter: Int = 3) = """{"wallMillis":1700000000000,"counter":$counter,"deviceId":"$DEVICE"}"""

    @Test fun aDeviceRefusalUsesTheAllowanceAndNeverTheCountOrMessage() {
        fun account(fields: String) = """{"account":{"status":"active","createdAt":"now",
            "usage":{"novels":1,"chapterStates":0,"categories":0,"sources":0,"devices":4}$fields}}"""
        val refusal = """{"quotaCode":"devices","message":"Limit reached"}"""
        for ((answer, expected) in listOf(
            account(""","entitlements":{"devices":0}""") to SyncPause.PLAN_ENDED,
            account(""","entitlements":{"devices":2}""") to SyncPause.DEVICE,
            account(""","entitlements":{"devices":8}""") to SyncPause.DEVICE,
            account("") to SyncPause.UNKNOWN,
            account(""","entitlements":{}""") to SyncPause.UNKNOWN,
            account(""","entitlements":{"devices":"0"}""") to SyncPause.UNKNOWN,
            "not json" to SyncPause.UNKNOWN,
        )) {
            val wire = Wire()
            wire.answer(refusal, 402)
            wire.answer(answer)
            val error = failure { wire.remote.pull(DEVICE, null, 200) }
            assertEquals(RemoteFailure.QUOTA_EXCEEDED, error.failure)
            assertEquals("devices", error.quotaCode)
            assertEquals(expected, error.pause)
            assertEquals(2, wire.requests.size)
            assertEquals("GET", wire.requests.last().method)
            assertEquals("https://sync.example/v1/account", wire.requests.last().url)
        }
    }

    @Test fun accountLookupCannotRecurseRefreshOrReplaceTheOriginalRefusal() {
        for (status in listOf(401, 402, 503, null)) {
            val wire = Wire()
            val tokens = mutableListOf<Boolean>()
            val remote = HttpSyncRemote.withRefresh("https://sync.example", { tokens += it; "token" }, wire)
            val refusal = """{"quotaCode":"devices"}"""
            wire.answer(refusal, 402)
            if (status == null) wire.fail(IOException("offline")) else wire.answer(refusal, status)
            val error = failure { remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1")) }
            assertEquals(RemoteFailure.QUOTA_EXCEEDED, error.failure)
            assertEquals("devices", error.quotaCode)
            assertEquals(SyncPause.UNKNOWN, error.pause)
            assertEquals(listOf(false), tokens)
            assertEquals(2, wire.requests.size)
        }
    }

    @Test fun aDeviceRegistersWithItsPlatformVersionAndName() = runBlocking {
        val wire = Wire()
        wire.answer("""{"device":{"id":"$DEVICE","platform":"android","appVersion":"1.2.3","createdAt":"2026-12-15T01:27:46.573Z"}}""")
        wire.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1.2.3", "Pixel"))

        val request = wire.requests.single()
        assertEquals("PUT", request.method)
        assertEquals("https://sync.example/v1/devices/$DEVICE", request.url)
        assertEquals(
            mapOf(
                "authorization" to "Bearer token", "crucible-version" to "2026-12-01",
                "accept" to "application/json", "content-type" to "application/json",
            ),
            request.headers,
        )
        assertEquals(json("""{"platform":"android","appVersion":"1.2.3","displayName":"Pixel"}"""), json(request.body!!))
    }

    @Test fun aRegistrationFitsWhatTheServiceTakes() = runBlocking {
        val wire = Wire()
        val names = mapOf(
            SyncDevice.Platform.ANDROID to "android", SyncDevice.Platform.DESKTOP_WINDOWS to "desktop_windows",
            SyncDevice.Platform.DESKTOP_MACOS to "desktop_macos", SyncDevice.Platform.DESKTOP_LINUX to "desktop_linux",
        )
        assertEquals(SyncDevice.Platform.entries.toSet(), names.keys)
        for ((platform, name) in names) {
            wire.answer("{}")
            wire.remote.register(DEVICE, SyncDevice(platform, "1.0"))
            assertEquals(json("""{"platform":"$name","appVersion":"1.0"}"""), json(wire.requests.last().body!!))
        }

        // The service counts code points: 100 for a name, 64 for a version.
        wire.answer("{}")
        wire.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, " " + "9".repeat(70), "😀".repeat(101)))
        assertEquals(
            json("""{"platform":"android","appVersion":"${"9".repeat(64)}","displayName":"${"😀".repeat(100)}"}"""),
            json(wire.requests.last().body!!),
        )
        wire.answer("{}")
        wire.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "  ", "  "))
        assertEquals(json("""{"platform":"android","appVersion":"unknown"}"""), json(wire.requests.last().body!!))
    }

    @Test fun everyEditGoesAsTheModelWritesIt() = runBlocking {
        val wire = Wire()
        wire.answer("""{"results":[],"serverTime":"2026-12-15T01:27:46.612Z"}""")
        val edits = listOf(
            SyncEdit.PutNovel(
                NOVEL, -7, "/n/1", Membership(true, 4), NovelSnapshot("Title", "Author", "https://cover", "Source"),
                NovelOverrides(title = "Mine"), Choice.Set(CATEGORY), Choice.Set(9),
            ),
            SyncEdit.PutNovel(
                NOVEL, Long.MAX_VALUE, "/n/1", Membership(false, 0), NovelSnapshot("Title"), NovelOverrides(),
                Choice.Clear, Choice.Clear,
            ),
            SyncEdit.PutNovel(NOVEL, 1, "/n/1"),
            SyncEdit.PutCategory(CATEGORY, "Shelf", 2, true),
            SyncEdit.PutCategory(CATEGORY, hidden = false),
            SyncEdit.DeleteCategory(CATEGORY),
            SyncEdit.PutChapterState(
                CHAPTER, NOVEL, "/c/1", ReadIntent(true, ReadCause.EXPLICIT), 1_700_000_000_123, ChapterProgress(0.5, "anchor"),
            ),
            SyncEdit.PutChapterState(CHAPTER, NOVEL, "/c/1", ReadIntent(false, ReadCause.AUTOMATIC), progress = ChapterProgress(1.0)),
            SyncEdit.PutChapterState(CHAPTER, NOVEL, "/c/1", ReadIntent(true, ReadCause.BULK), 1_577_836_800_000),
            SyncEdit.PutChapterState(CHAPTER, NOVEL, "/c/1"),
            // A label by itself; what the service would refuse is left out.
            SyncEdit.PutChapterState(CHAPTER, NOVEL, "/c/1", chapterTitle = " One ", chapterNumber = 12.5),
            SyncEdit.PutChapterState(CHAPTER, NOVEL, "/c/1", chapterTitle = " ", chapterNumber = -1.0),
            SyncEdit.PutResume(NOVEL, CHAPTER, "anchor", "One", 0.0),
            SyncEdit.PutResume(NOVEL, CHAPTER, chapterTitle = "😀".repeat(501), chapterNumber = Double.NaN),
        )
        wire.remote.push(DEVICE, "push-1", edits.mapIndexed { at, edit -> StampedEdit(edit, stamp.copy(counter = at)) })

        val request = wire.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://sync.example/v1/sync/push", request.url)
        assertEquals(
            json(
                """
                {"clientToken":"push-1","deviceId":"$DEVICE","mutations":[
                {"putNovel":{"novelId":"$NOVEL","sourceId":"-7","novelUrl":"/n/1","hlc":${hlc(0)},"inLibrary":true,
                 "baseMembershipRevision":4,"snapshot":{"title":"Title","author":"Author","coverUrl":"https://cover","sourceName":"Source"},
                 "overrides":{"title":"Mine"},"categoryId":"$CATEGORY","rating":9}},
                {"putNovel":{"novelId":"$NOVEL","sourceId":"9223372036854775807","novelUrl":"/n/1","hlc":${hlc(1)},"inLibrary":false,
                 "baseMembershipRevision":0,"snapshot":{"title":"Title"},"overrides":{},"clearCategory":true,"clearRating":true}},
                {"putNovel":{"novelId":"$NOVEL","sourceId":"1","novelUrl":"/n/1","hlc":${hlc(2)}}},
                {"putCategory":{"categoryId":"$CATEGORY","hlc":${hlc(3)},"name":"Shelf","order":2,"hidden":true}},
                {"putCategory":{"categoryId":"$CATEGORY","hlc":${hlc(4)},"hidden":false}},
                {"deleteCategory":{"categoryId":"$CATEGORY","hlc":${hlc(5)}}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(6)},
                 "read":{"read":true,"cause":"explicit"},"firstReadAt":"2023-11-14T22:13:20.123Z","progress":{"fraction":0.5,"anchor":"anchor"}}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(7)},
                 "read":{"read":false,"cause":"automatic"},"progress":{"fraction":1.0}}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(8)},
                 "read":{"read":true,"cause":"bulk"},"firstReadAt":"2020-01-01T00:00:00Z"}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(9)}}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(10)},
                 "chapterTitle":"One","chapterNumber":12.5}},
                {"putChapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","hlc":${hlc(11)}}},
                {"putResume":{"novelId":"$NOVEL","chapterId":"$CHAPTER","hlc":${hlc(12)},"anchor":"anchor",
                 "chapterTitle":"One","chapterNumber":0.0}},
                {"putResume":{"novelId":"$NOVEL","chapterId":"$CHAPTER","hlc":${hlc(13)},"chapterTitle":"${"😀".repeat(500)}"}}
                ]}
                """,
            ),
            json(request.body!!),
        )
    }

    @Test fun aPushAnswerIsReadResultByResult() = runBlocking {
        val wire = Wire()
        // The first four results are a recorded answer.
        wire.answer(
            """
            {"results":[
            {"applied":{"record":{"category":{"categoryId":"$CATEGORY","name":"Fav","order":2,"hidden":false,"seq":1,"hlc":${hlc(0)}}}}},
            {"rejected":{"reason":"category_name_required"}},
            {"applied":{"record":{"tombstone":{"kind":"category","id":"$CATEGORY","seq":2,"hlc":${hlc(2)}}}}},
            {"rejected":{"reason":"clock_ahead","serverTime":"2026-12-15T01:27:46.612Z"}},
            {"alreadyApplied":{"record":{"novel":{"novelId":"$NOVEL","sourceId":"-7","novelUrl":"/n/1","inLibrary":true,
             "membershipRevision":5,"snapshot":{"title":"Title","author":"Author","coverUrl":"https://cover","sourceName":"Source"},
             "overrides":{"author":"Me"},"categoryId":"$CATEGORY","rating":9,"seq":3,"hlc":${hlc(4)}}}}},
            {"superseded":{"record":{"chapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","read":true,
             "firstReadAt":"2023-11-14T22:13:20.123Z","progress":{"fraction":0.25,"anchor":"anchor"},"seq":4,"hlc":${hlc(5)}}}}},
            {"rejected":{"reason":"quota_exceeded","quotaCode":"novels"}},
            {"rejected":{"reason":"invalid_first_read"}},{"rejected":{"reason":"id_mismatch"}},
            {"rejected":{"reason":"base_revision_required"}},{"rejected":{"reason":"record_too_large"}},
            {"rejected":{"reason":"a_reason_from_a_later_service"}},
            {"anOutcomeFromALaterService":{"record":{}}}
            ],"serverTime":"2026-12-15T01:27:46.612Z"}
            """,
        )
        val answer = wire.remote.push(DEVICE, "push-1", listOf(StampedEdit(SyncEdit.DeleteCategory(CATEGORY), stamp)))

        val serverTime = 1_797_298_066_612
        assertEquals(serverTime, answer.serverTime)
        assertEquals(
            listOf(
                EditResult.Accepted(EditResult.Outcome.APPLIED, SyncRecord.Category(CATEGORY, "Fav", 2, false, 1, stamp.copy(counter = 0))),
                EditResult.Rejected(Rejection.CATEGORY_NAME_REQUIRED),
                EditResult.Accepted(
                    EditResult.Outcome.APPLIED,
                    SyncRecord.Deleted(RecordRef(RecordKind.CATEGORY, CATEGORY), 2, stamp.copy(counter = 2)),
                ),
                EditResult.Rejected(Rejection.CLOCK_AHEAD, serverTime),
                EditResult.Accepted(
                    EditResult.Outcome.ALREADY_APPLIED,
                    SyncRecord.Novel(
                        NOVEL, -7, "/n/1", true, 5, NovelSnapshot("Title", "Author", "https://cover", "Source"),
                        NovelOverrides(author = "Me"), CATEGORY, 9, 3, stamp.copy(counter = 4),
                    ),
                ),
                EditResult.Accepted(
                    EditResult.Outcome.SUPERSEDED,
                    SyncRecord.ChapterState(
                        CHAPTER, NOVEL, "/c/1", true, 1_700_000_000_123, ChapterProgress(0.25, "anchor"), 4, stamp.copy(counter = 5),
                    ),
                ),
                EditResult.Rejected(Rejection.QUOTA_EXCEEDED, quotaCode = "novels"),
                EditResult.Rejected(Rejection.INVALID_FIRST_READ),
                EditResult.Rejected(Rejection.ID_MISMATCH),
                EditResult.Rejected(Rejection.BASE_REVISION_REQUIRED),
                EditResult.Rejected(Rejection.RECORD_TOO_LARGE),
                EditResult.Rejected(Rejection.OTHER),
                // An outcome this version does not know is not read as accepted.
                EditResult.Rejected(Rejection.OTHER),
            ),
            answer.results,
        )
    }

    @Test fun aPullAsksFromTheCursorAndReadsEveryKind() = runBlocking {
        val wire = Wire()
        wire.answer("""{"changes":[],"cursor":"c1.1.0","upToDate":true,"serverTime":"2026-12-15T01:27:46.592Z"}""")
        assertEquals(PullResponse(emptyList(), "c1.1.0", true, 1_797_298_066_592), wire.remote.pull(DEVICE, null, 200))
        assertEquals("GET", wire.requests.single().method)
        assertEquals("https://sync.example/v1/sync/changes?deviceId=$DEVICE&maxResults=200", wire.requests.single().url)
        assertNull(wire.requests.single().body)
        assertEquals(
            mapOf("authorization" to "Bearer token", "crucible-version" to "2026-12-01", "accept" to "application/json"),
            wire.requests.single().headers,
        )

        wire.answer(
            """
            {"changes":[
            {"novel":{"novelId":"$NOVEL","sourceId":"12","novelUrl":"/n/1","inLibrary":false,"membershipRevision":0,"seq":1,"hlc":${hlc(1)}}},
            {"novel":{"novelId":"$NOVEL","sourceId":"12","novelUrl":"/n/1","inLibrary":true,"membershipRevision":2,
             "snapshot":{"title":"Title","author":null},"overrides":{},"categoryId":null,"rating":null,"aLaterField":[1],"seq":2,"hlc":${hlc(2)}}},
            {"category":{"categoryId":"$CATEGORY","name":"Shelf","order":10000,"hidden":true,"seq":3,"hlc":${hlc(3)}}},
            {"chapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","read":false,"seq":4,"hlc":${hlc(4)}}},
            {"resume":{"novelId":"$NOVEL","chapterId":"$CHAPTER","anchor":"a","seq":5,"hlc":${hlc(5)}}},
            {"chapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","read":true,"seq":12,"hlc":${hlc(12)},
             "chapterTitle":"One","chapterNumber":42}},
            {"resume":{"novelId":"$NOVEL","chapterId":"$CHAPTER","seq":13,"hlc":${hlc(13)},"chapterTitle":"One","chapterNumber":42.5}},
            {"source":{"sourceId":"12","packageName":"a.b","installed":true,"seq":6,"hlc":${hlc(6)}}},
            {"tombstone":{"kind":"chapter_state","id":"$CHAPTER","seq":7,"hlc":${hlc(7)}}},
            {"tombstone":{"kind":"novel","id":"$NOVEL","seq":8,"hlc":${hlc(8)}}},
            {"tombstone":{"kind":"resume","id":"$NOVEL","seq":9,"hlc":${hlc(9)}}},
            {"tombstone":{"kind":"source","id":"12","seq":10,"hlc":${hlc(10)}}},
            {"tombstone":{"kind":"a_kind_from_a_later_service","id":"x","seq":11,"hlc":${hlc(11)}}},
            {"aKindFromALaterService":{"id":"x"}}
            ],"cursor":"c1.1.11.12","upToDate":false,"serverTime":"2026-12-15T03:27:46.592+02:00"}
            """,
        )
        val page = wire.remote.pull(DEVICE, "c1.1.0", 9_999)
        assertEquals("https://sync.example/v1/sync/changes?deviceId=$DEVICE&cursor=c1.1.0&maxResults=500", wire.requests.last().url)
        assertEquals("c1.1.11.12", page.cursor)
        assertFalse(page.upToDate)
        assertEquals(1_797_298_066_592, page.serverTime)
        fun at(counter: Int) = stamp.copy(counter = counter)
        assertEquals(
            listOf(
                SyncRecord.Novel(NOVEL, 12, "/n/1", false, 0, seq = 1, hlc = at(1)),
                SyncRecord.Novel(NOVEL, 12, "/n/1", true, 2, NovelSnapshot("Title"), NovelOverrides(), seq = 2, hlc = at(2)),
                SyncRecord.Category(CATEGORY, "Shelf", 10_000, true, 3, at(3)),
                SyncRecord.ChapterState(CHAPTER, NOVEL, "/c/1", false, seq = 4, hlc = at(4)),
                SyncRecord.Resume(NOVEL, CHAPTER, "a", 5, at(5)),
                SyncRecord.ChapterState(CHAPTER, NOVEL, "/c/1", true, seq = 12, hlc = at(12), chapterTitle = "One", chapterNumber = 42.0),
                SyncRecord.Resume(NOVEL, CHAPTER, seq = 13, hlc = at(13), chapterTitle = "One", chapterNumber = 42.5),
                SyncRecord.Source("12", "a.b", true, 6, at(6)),
                SyncRecord.Deleted(RecordRef(RecordKind.CHAPTER_STATE, CHAPTER), 7, at(7)),
                SyncRecord.Deleted(RecordRef(RecordKind.NOVEL, NOVEL), 8, at(8)),
                SyncRecord.Deleted(RecordRef(RecordKind.RESUME, NOVEL), 9, at(9)),
                SyncRecord.Deleted(RecordRef(RecordKind.SOURCE, "12"), 10, at(10)),
                // The last two are of kinds a later service added, and are passed over.
            ),
            page.changes,
        )

        wire.answer("""{"changes":[],"cursor":"c1.1.0","upToDate":true,"serverTime":"2026-12-15T01:27:46.592Z"}""")
        wire.remote.pull(DEVICE, "a b&c=d/é+%-._~Z9", 0)
        assertEquals(
            "https://sync.example/v1/sync/changes?deviceId=$DEVICE&cursor=a%20b%26c%3Dd%2F%C3%A9%2B%25-._~Z9&maxResults=1",
            wire.requests.last().url,
        )
    }

    @Test fun eachRefusalReadsAsItsFailure() {
        fun service(type: String, reason: String?) =
            """{"message":"Why.","requestId":"r-1",${reason?.let { """"reason":"$it",""" } ?: ""}"__type":"$type"}"""
        val cases = listOf(
            Triple(409, service("ConflictException", "cursor_expired"), RemoteFailure.CURSOR_EXPIRED),
            Triple(409, service("ConflictException", "request_in_flight"), RemoteFailure.REQUEST_IN_FLIGHT),
            Triple(409, service("ConflictException", "client_token_mismatch"), RemoteFailure.TOKEN_MISMATCH),
            Triple(409, service("ConflictException", "a_later_reason"), RemoteFailure.UNAVAILABLE),
            Triple(400, service("ValidationException", "device_not_registered"), RemoteFailure.DEVICE_NOT_REGISTERED),
            Triple(400, service("ValidationException", "field_validation_failed"), RemoteFailure.INVALID),
            Triple(400, service("ValidationException", "cannot_parse"), RemoteFailure.INVALID),
            Triple(400, service("ValidationException", "client_token_required"), RemoteFailure.INVALID),
            Triple(400, service("ValidationException", "unknown_operation"), RemoteFailure.INVALID),
            Triple(403, service("AccessDeniedException", "unauthenticated"), RemoteFailure.SIGNED_OUT),
            Triple(403, service("AccessDeniedException", "account_not_provisioned"), RemoteFailure.ACCOUNT_NOT_PROVISIONED),
            Triple(403, service("AccessDeniedException", "account_deleting"), RemoteFailure.ACCOUNT_DELETING),
            Triple(403, service("AccessDeniedException", "a_later_reason"), RemoteFailure.ACCOUNT_UNAVAILABLE),
            Triple(402, service("ServiceQuotaExceededException", null), RemoteFailure.QUOTA_EXCEEDED),
            Triple(402, service("PlanLimitException", "device_limit"), RemoteFailure.QUOTA_EXCEEDED),
            Triple(402, service("org.grimoireapp.cloud#PlanLimitException", "book_storage"), RemoteFailure.QUOTA_EXCEEDED),
            Triple(429, service("ThrottlingException", null), RemoteFailure.UNAVAILABLE),
            Triple(500, service("InternalServerException", null), RemoteFailure.UNAVAILABLE),
            Triple(404, service("ResourceNotFoundException", null), RemoteFailure.UNAVAILABLE),
            Triple(409, service("org.grimoireapp.cloud#ConflictException", "cursor_expired"), RemoteFailure.CURSOR_EXPIRED),
            // An error a later service added: its status says what it can.
            Triple(409, service("AnErrorFromALaterService", "cursor_expired"), RemoteFailure.UNAVAILABLE),
            Triple(402, service("AnErrorFromALaterService", null), RemoteFailure.QUOTA_EXCEEDED),
            Triple(422, service("AnErrorFromALaterService", null), RemoteFailure.INVALID),
            // The service's own word for busy or failed counts for more than the status it came with.
            Triple(400, service("ThrottlingException", null), RemoteFailure.UNAVAILABLE),
            Triple(400, service("InternalServerException", null), RemoteFailure.UNAVAILABLE),
            Triple(422, service("com.example.availability#ThrottlingException", null), RemoteFailure.UNAVAILABLE),
            // Not the service's own answers. Only a status that can be about what was sent is invalid.
            Triple(401, "", RemoteFailure.SIGNED_OUT),
            Triple(402, "", RemoteFailure.QUOTA_EXCEEDED),
            Triple(400, "Bad request", RemoteFailure.INVALID),
            Triple(413, "Too large", RemoteFailure.INVALID),
            Triple(414, "", RemoteFailure.INVALID),
            Triple(422, "{}", RemoteFailure.INVALID),
            Triple(431, "", RemoteFailure.INVALID),
            Triple(403, "<html>Forbidden</html>", RemoteFailure.UNAVAILABLE),
            Triple(404, "Not found", RemoteFailure.UNAVAILABLE),
            Triple(405, "", RemoteFailure.UNAVAILABLE),
            Triple(408, "", RemoteFailure.UNAVAILABLE),
            Triple(409, "[]", RemoteFailure.UNAVAILABLE),
            Triple(429, "", RemoteFailure.UNAVAILABLE),
            Triple(499, "", RemoteFailure.UNAVAILABLE),
            Triple(502, "Bad gateway", RemoteFailure.UNAVAILABLE),
            Triple(503, """{"__type":7,"reason":[]}""", RemoteFailure.UNAVAILABLE),
            Triple(302, "", RemoteFailure.UNAVAILABLE),
            Triple(199, "", RemoteFailure.UNAVAILABLE),
        )
        for ((status, body, expected) in cases) {
            val wire = Wire()
            repeat(3) { wire.answer(body, status) }
            val calls = listOf<suspend () -> Unit>(
                { wire.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1.0")) },
                { wire.remote.push(DEVICE, "push-1", listOf(StampedEdit(SyncEdit.DeleteCategory(CATEGORY), stamp))) },
                { wire.remote.pull(DEVICE, null, 200) },
            )
            for (call in calls) assertEquals("$status $body", expected, failure(call).failure)
        }

        val wire = Wire()
        wire.answer(service("ConflictException", "cursor_expired"), 409)
        assertEquals("CURSOR_EXPIRED (HTTP 409)", failure { wire.remote.pull(DEVICE, "c1.0.0", 200) }.message)
    }

    @Test fun onlyTheServicesOwnRateLimitSaysThatNothingWasApplied() = runBlocking {
        // The daily limit, as the service sends it: a wait past an hour is only in the header.
        val daily = Wire()
        daily.answer(
            """{"message":"Daily sync rate limit reached. Try again after UTC midnight.","requestId":"r-1","__type":"ThrottlingException"}""",
            status = 429, headers = mapOf("Retry-After" to "16842"),
        )
        val refused = failure { daily.remote.push(DEVICE, "push-1", emptyList()) }
        assertTrue(refused.throttled)
        assertEquals(16_842L, refused.retryAfterSeconds)

        // A gateway in front of the service knows nothing of an earlier try with the same token.
        val gateway = Wire()
        gateway.answer("""{"message":"Too Many Requests"}""", status = 429, headers = mapOf("Retry-After" to "3"))
        val between = failure { gateway.remote.push(DEVICE, "push-1", emptyList()) }
        assertFalse(between.throttled)
        assertEquals(3L, between.retryAfterSeconds)
    }

    @Test fun throttlingAndQuotaMetadataAreParsedFromRefusals() {
        // 429 ThrottlingException with body retryAfterSeconds.
        val bodyThrottle = Wire()
        bodyThrottle.answer(
            """{"message":"Slow down.","requestId":"r-1","retryAfterSeconds":30,"__type":"ThrottlingException"}""",
            status = 429,
            headers = mapOf("Retry-After" to "90"),
        )
        val fromBody = failure { bodyThrottle.remote.pull(DEVICE, null, 200) }
        assertEquals(RemoteFailure.UNAVAILABLE, fromBody.failure)
        assertEquals(30L, fromBody.retryAfterSeconds)
        assertNull(fromBody.quotaCode)

        // 429 fallback to numeric HTTP Retry-After header (case-insensitive) when body omits retryAfterSeconds.
        val headerThrottle = Wire()
        headerThrottle.answer(
            """{"message":"Slow down.","__type":"ThrottlingException"}""",
            status = 429,
            headers = mapOf("Retry-After" to " 45 "),
        )
        val fromHeader = failure { headerThrottle.remote.pull(DEVICE, null, 200) }
        assertEquals(RemoteFailure.UNAVAILABLE, fromHeader.failure)
        assertEquals(45L, fromHeader.retryAfterSeconds)

        // Non-numeric Retry-After (HTTP-date) or negative values are ignored cleanly.
        val nonNumeric = Wire()
        nonNumeric.answer("", status = 429, headers = mapOf("retry-after" to "Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(failure { nonNumeric.remote.pull(DEVICE, null, 200) }.retryAfterSeconds)

        // Negative retryAfterSeconds in body falls back to a valid Retry-After header; negative header yields null.
        val negBodyFallback = Wire()
        negBodyFallback.answer(
            """{"message":"Slow down.","retryAfterSeconds":-5,"__type":"ThrottlingException"}""",
            status = 429,
            headers = mapOf("Retry-After" to "20"),
        )
        assertEquals(20L, failure { negBodyFallback.remote.pull(DEVICE, null, 200) }.retryAfterSeconds)

        val negHeader = Wire()
        negHeader.answer(
            """{"message":"Slow down.","__type":"ThrottlingException"}""",
            status = 429,
            headers = mapOf("Retry-After" to "-3"),
        )
        assertNull(failure { negHeader.remote.pull(DEVICE, null, 200) }.retryAfterSeconds)

        // 402 ServiceQuotaExceededException with quotaCode.
        for (code in listOf("novels", "chapter_states", "categories", "sources", "devices")) {
            val quota = Wire()
            quota.answer(
                """{"message":"Limit reached.","requestId":"r-2","quotaCode":"$code","__type":"ServiceQuotaExceededException"}""",
                status = 402,
            )
            if (code == "devices") quota.answer("{}", 503)
            val err = failure { quota.remote.push(DEVICE, "push-1", listOf(StampedEdit(SyncEdit.DeleteCategory(CATEGORY), stamp))) }
            assertEquals(RemoteFailure.QUOTA_EXCEEDED, err.failure)
            assertEquals(code, err.quotaCode)
            assertNull(err.retryAfterSeconds)
        }

        // 402 PlanLimitException with reason (device_limit, book_storage).
        for (reason in listOf("device_limit", "book_storage")) {
            val plan = Wire()
            plan.answer(
                """{"message":"Plan limit reached.","requestId":"r-3","reason":"$reason","__type":"PlanLimitException"}""",
                status = 402,
            )
            val err = failure { plan.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1.0")) }
            assertEquals(RemoteFailure.QUOTA_EXCEEDED, err.failure)
            assertEquals(reason, err.quotaCode)
            assertNull(err.retryAfterSeconds)
        }

        // Bare HTTP 402 without __type falls back to QUOTA_EXCEEDED with null quotaCode.
        val bare = Wire()
        bare.answer("""{"message":"Payment required."}""", status = 402)
        val bareErr = failure { bare.remote.pull(DEVICE, null, 200) }
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, bareErr.failure)
        assertNull(bareErr.quotaCode)
        assertNull(bareErr.retryAfterSeconds)
    }

    @Test fun sessionBackedRemoteRefreshesTokenOnceOnSignedOut() = runBlocking {
        // 403 unauthenticated triggers exactly one forced refresh, then succeeds.
        val wire = Wire()
        wire.answer(
            """{"message":"Expired.","reason":"unauthenticated","__type":"AccessDeniedException"}""",
            status = 403,
        )
        wire.answer("""{"changes":[],"cursor":"c1.1.0","upToDate":true,"serverTime":"2026-12-15T01:27:46.592Z"}""")
        val calls = ArrayList<Boolean>()
        val session = SyncSession(
            accountId = "sub-123",
            endpoint = "https://sync.example/",
            email = "reader@example.com",
            displayName = "Reader",
        ) { forceRefresh ->
            calls += forceRefresh
            if (forceRefresh) "fresh-id-token" else "stale-id-token"
        }
        val remote = HttpSyncRemote(session, wire)
        val page = remote.pull(DEVICE, null, 200)
        assertEquals("c1.1.0", page.cursor)
        assertEquals(listOf(false, true), calls)
        assertEquals(listOf("Bearer stale-id-token", "Bearer fresh-id-token"), wire.requests.map { it.headers["authorization"] })
        assertEquals("sub-123", session.accountId)
        assertEquals("reader@example.com", session.email)
        assertEquals("Reader", session.displayName)

        // 401 fallback also triggers one forced refresh and stops after 1 retry if still signed out.
        val stuck = Wire()
        stuck.answer("", status = 401)
        stuck.answer("", status = 401)
        val stuckCalls = ArrayList<Boolean>()
        val stuckRemote = HttpSyncRemote.withRefresh("https://sync.example", { force ->
            stuckCalls += force
            if (force) "still-bad" else "old-bad"
        }, stuck)
        assertEquals(RemoteFailure.SIGNED_OUT, failure { stuckRemote.pull(DEVICE, null, 200) }.failure)
        assertEquals(listOf(false, true), stuckCalls)
        assertEquals(2, stuck.requests.size)

        // Null on forced refresh fails immediately without a second HTTP call.
        val loggedOut = Wire()
        loggedOut.answer(
            """{"message":"Expired.","reason":"unauthenticated","__type":"AccessDeniedException"}""",
            status = 403,
        )
        val loggedOutCalls = ArrayList<Boolean>()
        val loggedOutRemote = HttpSyncRemote.withRefresh("https://sync.example", { force ->
            loggedOutCalls += force
            if (force) null else "stale"
        }, loggedOut)
        assertEquals(RemoteFailure.SIGNED_OUT, failure { loggedOutRemote.pull(DEVICE, null, 200) }.failure)
        assertEquals(listOf(false, true), loggedOutCalls)
        assertEquals(1, loggedOut.requests.size)

        // ACCOUNT_NOT_PROVISIONED and ACCOUNT_DELETING do NOT trigger token refresh.
        for (reason in listOf("account_not_provisioned", "account_deleting")) {
            val otherWire = Wire()
            otherWire.answer(
                """{"message":"No.","reason":"$reason","__type":"AccessDeniedException"}""",
                status = 403,
            )
            val otherCalls = ArrayList<Boolean>()
            val otherRemote = HttpSyncRemote.withRefresh("https://sync.example", { force ->
                otherCalls += force
                "tok"
            }, otherWire)
            failure { otherRemote.pull(DEVICE, null, 200) }
            assertEquals(reason, listOf(false), otherCalls)
            assertEquals(reason, 1, otherWire.requests.size)
        }
    }

    @Test fun aRefusedPushNamesTheEditsTheServiceCouldNotRead() {
        fun refused(body: String, status: Int = 400): SyncRemoteException {
            val wire = Wire()
            wire.answer(body, status)
            return failure { wire.remote.push(DEVICE, "push-1", listOf(StampedEdit(SyncEdit.DeleteCategory(CATEGORY), stamp))) }
        }
        // A recorded answer.
        val named = refused(
            """{"message":"mutations/0/putCategory/categoryId: must match the pattern ^cat_[a-z2-7]{26}${'$'} (and 1 more)","requestId":"r-1","reason":"field_validation_failed","fieldList":[{"name":"mutations/0/putCategory/categoryId","message":"must match the pattern ^cat_[a-z2-7]{26}${'$'}"},{"name":"mutations/1/putCategory/name","message":"length must be between 1 and 500, inclusive"}],"__type":"ValidationException"}""",
        )
        assertEquals(RemoteFailure.INVALID, named.failure)
        assertEquals(listOf(0, 1), named.unreadable)

        fun fields(vararg names: String) = names.joinToString(",", """{"__type":"ValidationException","fieldList":[""", "]}") {
            """{"name":$it,"message":"Why."}"""
        }
        assertEquals(
            listOf(12, 3, 39),
            refused(fields("\"mutations/12/putNovel/snapshot/author\"", "\"mutations/3\"", "\"mutations/12/putNovel/rating\"", "\"mutations/39/x\"")).unreadable,
        )
        // Not the path of an edit: the service named none.
        val none = listOf(
            fields("\"\"", "\"mutations\"", "\"mutations/\"", "\"mutations/x/name\"", "\"mutations/-1/name\"", "\"deviceId\""),
            fields("\"clientToken\"", "\"xmutations/1/name\"", "\"mutations/1x/name\"", "7", "null", "\"mutations/99999999999999999999\""),
            """{"__type":"ValidationException","reason":"cannot_parse","fieldList":[{"name":"","message":"unknown variant"}]}""",
            """{"__type":"ValidationException","reason":"field_validation_failed"}""",
            """{"__type":"ValidationException","fieldList":{"name":"mutations/1"}}""",
            """{"__type":"ValidationException","fieldList":["mutations/1", 1, null, []]}""",
        )
        for (body in none) assertEquals(body, emptyList<Int>(), refused(body).unreadable)
        // Only an invalid request names edits.
        assertEquals(emptyList<Int>(), refused(fields("\"mutations/1/name\"").replace("ValidationException", "ConflictException"), 409).unreadable)
        val unregistered = refused(fields("\"mutations/1/name\"").replace("{\"__type\"", "{\"reason\":\"device_not_registered\",\"__type\""))
        assertEquals(RemoteFailure.DEVICE_NOT_REGISTERED, unregistered.failure)
        assertEquals(emptyList<Int>(), unregistered.unreadable)
        // Nor does an error that is not the service's word for an invalid request, though its status reads as one.
        val other = refused(fields("\"mutations/1/name\"").replace("ValidationException", "AnErrorFromALaterService"))
        assertEquals(RemoteFailure.INVALID, other.failure)
        assertEquals(emptyList<Int>(), other.unreadable)
    }

    @Test fun theTokenNeverCrossesANetworkInTheClear() = runBlocking {
        val refused = listOf(
            "http://sync.example", "http://192.168.1.5:8080", "//sync.example", "//localhost:8080", "http://127.0.0.1.sync.example", "http://localhost.sync.example",
            "ftp://sync.example", "sync.example", "", "https://", "https://user:secret@sync.example",
            "https://sync.example?stage=one", "https://sync.example#top", "https://sync example",
        )
        for (endpoint in refused) {
            val failure = assertThrows(endpoint, IllegalArgumentException::class.java) { HttpSyncRemote(endpoint, { "token" }, Wire()) }
            // What is refused may hold a password.
            assertFalse(endpoint, endpoint.isNotEmpty() && endpoint in failure.message!!)
        }

        val accepted = mapOf(
            "https://sync.example" to "https://sync.example", "HTTPS://sync.example:8443/" to "HTTPS://sync.example:8443",
            "https://sync.example/stage/one//" to "https://sync.example/stage/one", "http://localhost:8080" to "http://localhost:8080",
            "http://127.0.0.1:8080/" to "http://127.0.0.1:8080", "http://[::1]:8080" to "http://[::1]:8080",
        )
        for ((endpoint, base) in accepted) {
            val wire = Wire()
            wire.answer("{}")
            HttpSyncRemote(endpoint, { "token" }, wire).register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"))
            assertEquals("$base/v1/devices/$DEVICE", wire.requests.single().url)
        }
    }

    @Test fun nobodySignedInSendsNothing() {
        val wire = Wire(token = null)
        assertEquals(RemoteFailure.SIGNED_OUT, failure { wire.remote.pull(DEVICE, null, 200) }.failure)
        assertEquals(RemoteFailure.SIGNED_OUT, failure { wire.remote.register(DEVICE, SyncDevice(SyncDevice.Platform.ANDROID, "1")) }.failure)
        assertTrue(wire.requests.isEmpty())
    }

    @Test fun noAnswerIsUnavailable() {
        val wire = Wire()
        val lost = IOException("Connection reset")
        wire.fail(lost)
        val failure = failure { wire.remote.pull(DEVICE, null, 200) }
        assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
        assertNull(failure.cause)

        // The token could not be fetched: the same.
        val remote = HttpSyncRemote("https://sync.example", { throw lost }, wire)
        assertEquals(RemoteFailure.UNAVAILABLE, failure { remote.pull(DEVICE, null, 200) }.failure)
        assertEquals(1, wire.requests.size)
    }

    /** The service may have applied the push, so its edits must not be set aside as unreadable. */
    @Test fun anAnswerThatDoesNotReadIsUnavailableAndNotARefusal() {
        val time = """"serverTime":"2026-12-15T01:27:46.612Z""""
        val record = """"categoryId":"$CATEGORY","name":"Fav","order":2,"hidden":false"""
        val pushes = listOf(
            "", "not json", "[]", "null", """{"results":[]}""", """{"results":{},$time}""",
            """{"results":[],"serverTime":"yesterday"}""", """{"results":[],"serverTime":1797298066612}""",
            """{"results":[7],$time}""", """{"results":[{}],$time}""",
            """{"results":[{"applied":{"record":{}},"rejected":{"reason":"id_mismatch"}}],$time}""",
            // Two outcomes for one edit, of which the first reads.
            """{"results":[{"rejected":{"reason":"id_mismatch"},"superseded":{"record":{}}}],$time}""",
            """{"results":[{"applied":{}}],$time}""", """{"results":[{"rejected":{}}],$time}""",
            """{"results":[{"applied":{"record":{"aKindFromALaterService":{}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{$record,"hlc":${hlc()}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{$record,"seq":1}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{$record,"seq":"1","hlc":${hlc()}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{$record,"seq":1,"hlc":${hlc(70_000)}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{"categoryId":"$CATEGORY","name":7,"order":2,"hidden":false,"seq":1,"hlc":${hlc()}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"category":{"categoryId":"$CATEGORY","name":"Fav","order":2,"hidden":"no","seq":1,"hlc":${hlc()}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"novel":{"novelId":"$NOVEL","sourceId":"twelve","novelUrl":"/n/1","inLibrary":true,"membershipRevision":1,"seq":1,"hlc":${hlc()}}}}}],$time}""",
            """{"results":[{"applied":{"record":{"chapterState":{"chapterId":"$CHAPTER","novelId":"$NOVEL","chapterUrl":"/c/1","read":true,"progress":{"fraction":2.0},"seq":1,"hlc":${hlc()}}}}}],$time}""",
        )
        for (body in pushes) {
            val wire = Wire()
            wire.answer(body)
            val failure = failure { wire.remote.push(DEVICE, "push-1", listOf(StampedEdit(SyncEdit.DeleteCategory(CATEGORY), stamp))) }
            assertEquals(body, RemoteFailure.UNAVAILABLE, failure.failure)
        }

        val pulls = listOf(
            """{"changes":[],"upToDate":true,$time}""", """{"changes":[],"cursor":"c1.1.0",$time}""",
            """{"changes":[],"cursor":"c1.1.0","upToDate":"true",$time}""", """{"cursor":"c1.1.0","upToDate":true,$time}""",
            """{"changes":[{"tombstone":{"kind":"category","seq":2,"hlc":${hlc()}}}],"cursor":"c1.1.0","upToDate":true,$time}""",
            // Two kinds for one record, of which the first reads.
            """{"changes":[{"tombstone":{"kind":"category","id":"$CATEGORY","seq":2,"hlc":${hlc()}},"category":{}}],"cursor":"c1.1.0","upToDate":true,$time}""",
        )
        for (body in pulls) {
            val wire = Wire()
            wire.answer(body)
            assertEquals(body, RemoteFailure.UNAVAILABLE, failure { wire.remote.pull(DEVICE, null, 200) }.failure)
        }
    }

    @Test fun aTimeIsRfc3339ToTheMillisecond() {
        assertEquals("1970-01-01T00:00:00Z", timeText(0))
        assertEquals("2020-01-01T00:00:00Z", timeText(EARLIEST_FIRST_READ))
        assertEquals("2026-12-15T01:27:46.573Z", timeText(1_797_298_066_573))
        assertEquals("2026-12-15T01:27:46.570Z", timeText(1_797_298_066_570))

        assertEquals(1_797_298_066_573, timeMillis("2026-12-15T01:27:46.573Z"))
        assertEquals(1_797_298_066_000, timeMillis("2026-12-15T01:27:46Z"))
        assertEquals(1_797_298_066_573, timeMillis("2026-12-15T01:27:46.573999Z"))
        assertEquals(1_797_298_066_573, timeMillis("2026-12-15T03:27:46.573+02:00"))
        assertEquals(1_797_298_066_573, timeMillis("2026-12-14T20:27:46.573-05:00"))
        for (text in listOf("", "2026-12-15", "2026-12-15T01:27:46", "2026-13-15T01:27:46Z", "1797298066573", "+1000000000-01-01T00:00:00Z",
            // A time that reads, and is too far off to count in milliseconds.
            "+999999999-12-31T23:59:59Z", "-999999999-01-01T00:00:00Z",
        )) {
            assertThrows(text, IllegalArgumentException::class.java) { timeMillis(text) }
        }
    }

    @Test fun pushSerializesChapterMarksAndCursorAndReadsFeaturesAndAppliedResult() = runBlocking {
        val wire = Wire()
        val ch2 = SyncIds.chapterId(NOVEL, "/c/2")
        wire.answer(
            """
            {
              "results": [],
              "serverTime": "2026-12-15T01:27:46.612Z",
              "cursor": "c1.1.25",
              "features": {"chapterMarks": true, "pushCursor": true, "blocks": true, "actions": false, "unknownFuture": true},
              "chapterMarks": {
                "applied": {
                  "seqs": {"first": 6, "last": 25},
                  "records": [
                    {"chapterId": "$ch2", "novelId": "$NOVEL", "chapterUrl": "/c/2", "read": false, "seq": 25, "hlc": ${hlc(9)}, "chapterTitle": "Two", "chapterNumber": 2.0}
                  ],
                  "absent": [3],
                  "refused": [
                    {"reason": "quota_exceeded", "quotaCode": "chapter_states", "chapters": [4, 5]},
                    {"reason": "record_too_large", "chapters": [6]}
                  ]
                }
              }
            }
            """,
        )
        val marks = ChapterMarks(
            novelId = NOVEL,
            read = true,
            cause = ReadCause.BULK,
            hlc = stamp,
            firstReadAt = 1_700_000_000_000,
            chapters = listOf(
                ChapterMark("/c/1", " One ", 1.0),
                ChapterMark("/c/2", " ", -1.0),
            ),
        )
        val answer = wire.remote.push(
            deviceId = DEVICE,
            clientToken = "marks-1",
            edits = emptyList(),
            hiddenLock = null,
            cursor = "c1.1.5",
            chapterMarks = marks,
        )
        assertEquals(
            json(
                """
                {
                  "clientToken": "marks-1",
                  "deviceId": "$DEVICE",
                  "mutations": [],
                  "cursor": "c1.1.5",
                  "chapterMarks": {
                    "novelId": "$NOVEL",
                    "read": true,
                    "cause": "bulk",
                    "hlc": ${hlc(3)},
                    "firstReadAt": "2023-11-14T22:13:20Z",
                    "chapters": [
                      {"chapterUrl": "/c/1", "chapterTitle": "One", "chapterNumber": 1.0},
                      {"chapterUrl": "/c/2"}
                    ]
                  }
                }
                """,
            ),
            json(wire.requests.single().body!!),
        )
        assertEquals("c1.1.25", answer.cursor)
        assertEquals(SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true, actions = false), answer.features)
        assertEquals(
            ChapterMarksResult.Applied(
                ChapterMarksApplied(
                    seqs = SeqRange(6, 25),
                    records = listOf(
                        SyncRecord.ChapterState(ch2, NOVEL, "/c/2", false, seq = 25, hlc = stamp.copy(counter = 9), chapterTitle = "Two", chapterNumber = 2.0),
                    ),
                    pullNeeded = false,
                    absent = listOf(3),
                    refused = listOf(
                        RefusedMarks(Rejection.QUOTA_EXCEEDED, "chapter_states", listOf(4, 5)),
                        RefusedMarks(Rejection.RECORD_TOO_LARGE, null, listOf(6)),
                    ),
                ),
            ),
            answer.chapterMarks,
        )

        // Rejected chapterMarks (clock_ahead with serverTime, and invalid_first_read) and pullNeeded.
        wire.answer(
            """
            {
              "results": [],
              "serverTime": "2026-12-15T01:27:46.612Z",
              "chapterMarks": {"rejected": {"reason": "clock_ahead", "serverTime": "2026-12-15T01:27:46.000Z"}}
            }
            """,
        )
        val ahead = wire.remote.push(
            DEVICE, "marks-2", emptyList(), hiddenLock = null, cursor = null,
            chapterMarks = marks.copy(read = false, firstReadAt = null),
        )
        assertEquals(ChapterMarksResult.Rejected(Rejection.CLOCK_AHEAD, 1_797_298_066_000), ahead.chapterMarks)
        assertEquals(SyncFeatures(), ahead.features)

        wire.answer(
            """
            {
              "results": [],
              "serverTime": "2026-12-15T01:27:46.612Z",
              "chapterMarks": {"applied": {"pullNeeded": true}}
            }
            """,
        )
        val needPull = wire.remote.push(DEVICE, "marks-3", emptyList(), hiddenLock = null, cursor = null, chapterMarks = marks)
        assertEquals(ChapterMarksResult.Applied(ChapterMarksApplied(pullNeeded = true)), needPull.chapterMarks)
    }

    @Test fun pullSendsBlocksQueryAndParsesChapterBlocksAndFeatures() = runBlocking {
        val wire = Wire()
        val ch1 = SyncIds.chapterId(NOVEL, "/c/1")
        val ch2 = SyncIds.chapterId(NOVEL, "/c/2")
        val ch3 = SyncIds.chapterId(NOVEL, "/c/3")
        val customId = "chp_" + "z".repeat(26)
        wire.answer(
            """
            {
              "changes": [],
              "blocks": [
                {
                  "novelId": "$NOVEL",
                  "seq": 40,
                  "read": true,
                  "hlc": ${hlc(3)},
                  "firstReadAt": "2023-11-14T22:13:20Z",
                  "chapters": [
                    {"chapterUrl": "/c/1", "chapterTitle": "One", "chapterNumber": 1},
                    {"chapterUrl": "/c/2", "read": false, "noFirstRead": true, "hlc": ${hlc(5)}, "progress": {"fraction": 0.5, "anchor": "p5"}},
                    {"chapterUrl": "/c/3", "firstReadAt": "2022-01-01T00:00:00Z"},
                    {"chapterId": "$customId", "removed": true}
                  ]
                }
              ],
              "cursor": "c1.1.40",
              "upToDate": true,
              "serverTime": "2026-12-15T01:27:46.592Z",
              "features": {"blocks": true, "pushCursor": true}
            }
            """,
        )
        val page = wire.remote.pull(DEVICE, "c1.1.10", 200, blocks = true)
        assertEquals(
            "https://sync.example/v1/sync/changes?deviceId=$DEVICE&cursor=c1.1.10&maxResults=200&blocks=true",
            wire.requests.single().url,
        )
        assertEquals(SyncFeatures(blocks = true, pushCursor = true), page.features)
        assertEquals(1, page.blocks.size)
        val expanded = page.blocks.single().expand()
        assertEquals(
            listOf(
                SyncRecord.ChapterState(ch1, NOVEL, "/c/1", true, 1_700_000_000_000, null, 40, stamp, "One", 1.0),
                SyncRecord.ChapterState(ch2, NOVEL, "/c/2", false, null, ChapterProgress(0.5, "p5"), 40, stamp.copy(counter = 5)),
                SyncRecord.ChapterState(ch3, NOVEL, "/c/3", true, 1_640_995_200_000, null, 40, stamp),
                SyncRecord.Deleted(RecordRef(RecordKind.CHAPTER_STATE, customId), 40, stamp),
            ),
            expanded,
        )
    }

    @Test fun pushAndPullSerializeAndReadExtensionMutationsRecordsTombstonesAndRefusalCodes() = runBlocking {
        val wire = Wire()
        val repoId = "rep_bowt24kcltoivpdkqkxubj5ho3"
        val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val desktopUrl = "https://github.com/alice/my-exts/releases/download/latest/jar-index.json"
        val androidUrl = "https://github.com/alice/my-exts/releases/download/latest/index.json"
        val sourceId = "1274264049194160859"
        val pkg = "io.grimoire.extension.en.royalroad"

        wire.answer(
            """
            {
              "serverTime": "2026-12-25T12:00:00Z",
              "features": {"extensions": true},
              "results": [
                {"applied": {"record": {"repo": {"repoId": "$repoId", "added": true, "name": "Alice's Extensions", "desktop": {"indexUrl": "$desktopUrl", "publicKey": "$key"}, "seq": 1, "hlc": ${hlc(0)}}}}},
                {"applied": {"record": {"repo": {"repoId": "$repoId", "added": false, "seq": 2, "hlc": ${hlc(1)}}}}},
                {"applied": {"record": {"source": {"sourceId": "$sourceId", "packageName": "$pkg", "installed": true, "repoId": "official", "name": "Royal Road", "lang": "en", "seq": 3, "hlc": ${hlc(2)}}}}},
                {"applied": {"record": {"source": {"sourceId": "$sourceId", "packageName": "$pkg", "installed": false, "seq": 4, "hlc": ${hlc(3)}}}}},
                {"rejected": {"reason": "quota_exceeded", "detail": "repos"}},
                {"rejected": {"reason": "quota_exceeded", "quotaCode": "sources"}},
                {"rejected": {"reason": "id_mismatch", "detail": "not_found"}},
                {"rejected": {"reason": "id_mismatch", "detail": "extensions_disabled"}}
              ]
            }
            """,
        )
        // Payload-bearing uninstall/removal must be refused at the wire boundary before serialization.
        for (bad in listOf(
            SyncEdit.PutSource(sourceId, pkg, installed = false, repoId = "official", name = "Royal Road", lang = "en", onlyIfMissing = false),
            SyncEdit.PutRepo(repoId, added = false, android = AndroidRepoTarget(androidUrl), onlyIfMissing = false),
        )) {
            try {
                pushJson(DEVICE, "bad-tok", listOf(StampedEdit(bad, stamp)))
                fail("Expected wire refusal of payload-bearing removal/uninstall")
            } catch (_: IllegalArgumentException) {
            }
        }
        val edits = listOf(
            SyncEdit.PutRepo(repoId, added = true, name = " Alice's Extensions ", desktop = DesktopRepoTarget(desktopUrl, key), onlyIfMissing = false),
            SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false),
            SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", name = "Royal Road", lang = "en", onlyIfMissing = true),
            SyncEdit.PutSource(sourceId, pkg, installed = false, onlyIfMissing = false),
            SyncEdit.PutRepo(repoId, added = true, android = AndroidRepoTarget(androidUrl), onlyIfMissing = true),
            SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = repoId, onlyIfMissing = false),
            SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false),
            SyncEdit.PutSource(sourceId, pkg, installed = false, onlyIfMissing = false),
        )
        val pushed = wire.remote.push(
            DEVICE,
            "ext-1",
            edits.mapIndexed { i, edit -> StampedEdit(edit, stamp.copy(counter = i)) },
        )
        assertEquals(
            json(
                """
                {
                  "clientToken": "ext-1",
                  "deviceId": "$DEVICE",
                  "mutations": [
                    {"putRepo": {"repoId": "$repoId", "hlc": ${hlc(0)}, "added": true, "name": "Alice's Extensions", "desktop": {"indexUrl": "$desktopUrl", "publicKey": "$key"}, "onlyIfMissing": false}},
                    {"putRepo": {"repoId": "$repoId", "hlc": ${hlc(1)}, "added": false, "onlyIfMissing": false}},
                    {"putSource": {"sourceId": "$sourceId", "packageName": "$pkg", "hlc": ${hlc(2)}, "installed": true, "repoId": "official", "name": "Royal Road", "lang": "en", "onlyIfMissing": true}},
                    {"putSource": {"sourceId": "$sourceId", "packageName": "$pkg", "hlc": ${hlc(3)}, "installed": false, "onlyIfMissing": false}},
                    {"putRepo": {"repoId": "$repoId", "hlc": ${hlc(4)}, "added": true, "android": {"indexUrl": "$androidUrl"}, "onlyIfMissing": true}},
                    {"putSource": {"sourceId": "$sourceId", "packageName": "$pkg", "hlc": ${hlc(5)}, "installed": true, "repoId": "$repoId", "onlyIfMissing": false}},
                    {"putRepo": {"repoId": "$repoId", "hlc": ${hlc(6)}, "added": false, "onlyIfMissing": false}},
                    {"putSource": {"sourceId": "$sourceId", "packageName": "$pkg", "hlc": ${hlc(7)}, "installed": false, "onlyIfMissing": false}}
                  ]
                }
                """,
            ),
            json(wire.requests.single().body!!),
        )
        assertTrue(pushed.features.extensions)
        assertEquals(
            listOf(
                EditResult.Accepted(
                    EditResult.Outcome.APPLIED,
                    SyncRecord.Repo(repoId, true, "Alice's Extensions", null, DesktopRepoTarget(desktopUrl, key), 1, stamp.copy(counter = 0)),
                ),
                EditResult.Accepted(
                    EditResult.Outcome.APPLIED,
                    SyncRecord.Repo(repoId, false, seq = 2, hlc = stamp.copy(counter = 1)),
                ),
                EditResult.Accepted(
                    EditResult.Outcome.APPLIED,
                    SyncRecord.Source(sourceId, pkg, true, 3, stamp.copy(counter = 2), "official", "Royal Road", "en"),
                ),
                EditResult.Accepted(
                    EditResult.Outcome.APPLIED,
                    SyncRecord.Source(sourceId, pkg, false, 4, stamp.copy(counter = 3)),
                ),
                EditResult.Rejected(Rejection.QUOTA_EXCEEDED, detail = "repos"),
                EditResult.Rejected(Rejection.QUOTA_EXCEEDED, quotaCode = "sources"),
                EditResult.Rejected(Rejection.ID_MISMATCH, detail = "not_found"),
                EditResult.Rejected(Rejection.ID_MISMATCH, detail = "extensions_disabled"),
            ),
            pushed.results,
        )

        // Pull parses repo records and repo tombstones too.
        wire.answer(
            """
            {
              "changes": [
                {"repo": {"repoId": "$repoId", "added": true, "android": {"indexUrl": "$androidUrl"}, "seq": 10, "hlc": ${hlc(10)}}},
                {"tombstone": {"kind": "repo", "id": "$repoId", "seq": 11, "hlc": ${hlc(11)}}}
              ],
              "cursor": "c1.1.11",
              "upToDate": true,
              "serverTime": "2026-12-25T12:00:05Z",
              "features": {"extensions": true}
            }
            """,
        )
        val pulled = wire.remote.pull(DEVICE, "c1.1.9", 200)
        assertEquals(
            listOf(
                SyncRecord.Repo(repoId, true, android = AndroidRepoTarget(androidUrl), seq = 10, hlc = stamp.copy(counter = 10)),
                SyncRecord.Deleted(RecordRef(RecordKind.REPO, repoId), 11, stamp.copy(counter = 11)),
            ),
            pulled.changes,
        )
    }

    @Test fun emptyOrOversizedChapterBlockIsRefusedAsUnavailable() = runBlocking {
        val wire = Wire()
        // Empty block (0 chapters) violates the 1..2000 bound and must fail closed before taking any part of the page.
        wire.answer(
            """
            {
              "changes": [],
              "blocks": [{"novelId": "$NOVEL", "seq": 5, "read": true, "hlc": ${hlc(1)}, "chapters": []}],
              "cursor": "c1.1.5",
              "upToDate": true,
              "serverTime": "2026-12-15T01:27:46.592Z",
              "features": {"blocks": true}
            }
            """,
        )
        assertEquals(RemoteFailure.UNAVAILABLE, failure { wire.remote.pull(DEVICE, "c1.1.0", 200, blocks = true) }.failure)

        // Block with 2001 chapters also fails closed.
        val rows = (1..2_001).joinToString(",") { """{"chapterUrl":"/c/$it"}""" }
        wire.answer(
            """
            {
              "changes": [],
              "blocks": [{"novelId": "$NOVEL", "seq": 6, "read": true, "hlc": ${hlc(2)}, "chapters": [$rows]}],
              "cursor": "c1.1.6",
              "upToDate": true,
              "serverTime": "2026-12-15T01:27:46.592Z",
              "features": {"blocks": true}
            }
            """,
        )
        assertEquals(RemoteFailure.UNAVAILABLE, failure { wire.remote.pull(DEVICE, "c1.1.0", 200, blocks = true) }.failure)
    }

    private companion object {
        val DEVICE = "dev_" + "a".repeat(26)
        val NOVEL = "nvl_" + "b".repeat(26)
        val CHAPTER = "chp_" + "c".repeat(26)
        val CATEGORY = "cat_" + "d".repeat(26)
    }
}
