package io.grimoire.reading.sync

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.security.MessageDigest

/** Imported-book identity, the Book Locker's wire, and [HttpBookLocker]. */
class BookLockerTest {
    @get:Rule val folder = TemporaryFolder()

    private val bytes = "A book of a few bytes".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val url = "epub:sha256:$sha"
    private val novelId = SyncIds.novelId(-1, url)
    private val file = NovelFile(sha, bytes.size.toLong(), "epub", "application/epub+zip", "My Book.epub")

    // ---- Identity ----

    @Test fun anImportedBookIsKeyedByItsFormatAndHashUnderSourceMinusOne() {
        assertEquals(-1L, LocalBooks.SOURCE_ID)
        assertEquals(url, LocalBooks.novelUrl("epub", sha))
        assertEquals(SyncIds.epubNovelUrl(sha), LocalBooks.novelUrl("epub", sha))
        assertEquals("txt:sha256:$sha", LocalBooks.novelUrl("txt", sha))
        assertEquals(LocalBookKey(LocalBookFormat.EPUB, sha), LocalBooks.parse(url))
        assertEquals(LocalBookKey(LocalBookFormat.TXT, sha), LocalBooks.parse("txt:sha256:$sha"))
        assertEquals(novelId, LocalBooks.parse(url)!!.novelId)
        assertEquals(novelId, LocalBooks.novelId(LocalBookFormat.EPUB, sha))
        assertEquals(SyncIds.epubNovelId(-1, sha), novelId)
        // Not canonical: another format, uppercase, a legacy key, a chapter URL, a short hash.
        for (other in listOf("pdf:sha256:$sha", "epub:sha256:${sha.uppercase()}", "epub:$sha", "txt:1234", "$url/a.xhtml", "epub:sha256:abc")) {
            assertNull(other, LocalBooks.parse(other))
        }
        try {
            LocalBooks.novelUrl("epub", sha.uppercase())
            fail("Took an uppercase hash")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test fun theHashAndTheChecksumHeaderAreTheServicesOwn() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", LocalBooks.sha256(ByteArrayInputStream("abc".toByteArray())))
        // The service's own example: 32 bytes of 0x11.
        assertEquals("ERERERERERERERERERERERERERERERERERERERERERE=", LocalBooks.checksumHeader("1".repeat(64)))
        val stored = folder.newFile("book.epub").apply { writeBytes(bytes) }
        assertEquals(sha, LocalBooks.sha256(stored))
    }

    @Test fun aFileIsBoundedAndItsNameCleaned() {
        assertEquals(file.copy(fileName = "My Book.epub"), LocalBooks.file(url, bytes.size.toLong(), "/sdcard/Download/My Book.epub"))
        assertEquals(NovelFile(sha, 100_000_000, "txt", "text/plain"), LocalBooks.file("txt:sha256:$sha", 100_000_000))
        assertNull(LocalBooks.file(url, 0))
        assertNull(LocalBooks.file(url, 100_000_001))
        assertNull(LocalBooks.file("txt:legacy", 10))
        assertEquals("evil.txt", LocalBooks.fileName("..\\dir\\evil.txt"))
        assertEquals("Tab name.txt", LocalBooks.fileName(" Tab\tname‎.txt\u0000 "))
        assertNull(LocalBooks.fileName("  "))
        assertNull(LocalBooks.fileName("folder/"))
        assertEquals(500, LocalBooks.fileName("x".repeat(600))!!.length)
        for (bad in listOf<() -> Unit>(
            { NovelFile(sha.uppercase(), 1, "epub", "a") },
            { NovelFile(sha, 0, "epub", "a") },
            { NovelFile(sha, 100_000_001, "epub", "a") },
            { NovelFile(sha, 1, "EPUB", "a") },
            { NovelFile(sha, 1, "epub", "") },
            { NovelFile(sha, 1, "epub", "a", "") },
        )) {
            try {
                bad()
                fail("Took a file out of bounds")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test fun aFileGoesOnlyWithTheImportedBookItsHashNames() {
        SyncEdit.PutNovel(novelId, -1, url, file = file)
        for (edit in listOf<() -> Unit>(
            { SyncEdit.PutNovel(novelId, 0, url, file = file) },
            { SyncEdit.PutNovel(novelId, -1, "txt:sha256:$sha", file = file) },
            { SyncEdit.PutNovel(novelId, -1, "epub:sha256:${"0".repeat(64)}", file = file) },
        )) {
            try {
                edit()
                fail("A file went with another novel")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    // ---- Wire ----

    @Test fun aPutNovelCarriesItsFileAndARecordBringsOne() {
        val stamp = Hlc(1_700_000_000_000, 0, "dev")
        val push = pushJson("dev", "token", listOf(StampedEdit(SyncEdit.PutNovel(novelId, -1, url, file = file), stamp)))
        assertEquals(
            Json.parseToJsonElement(
                """{"putNovel":{"novelId":"$novelId","sourceId":"-1","novelUrl":"$url","hlc":{"wallMillis":1700000000000,"counter":0,"deviceId":"dev"},""" +
                    """"file":{"sha256":"$sha","size":${bytes.size},"format":"epub","mediaType":"application/epub+zip","fileName":"My Book.epub"}}}""",
            ),
            (push["mutations"] as kotlinx.serialization.json.JsonArray).single(),
        )
        val record = SyncRecord.Novel(novelId, -1, url, true, 1, NovelSnapshot("My Book"), seq = 3, hlc = stamp, file = file)
        val pulled = readPull(page(novelRecordJson(record)))
        assertEquals(record, pulled.changes.single())
        assertEquals(file, (pulled.changes.single() as SyncRecord.Novel).file)
        // Without a file, and with one of a format a later version adds.
        val bare = record.copy(file = null)
        assertEquals(bare, readPull(page(novelRecordJson(bare))).changes.single())
        val later = record.copy(file = file.copy(format = "pdf", mediaType = "application/pdf", fileName = null))
        assertEquals(later, readPull(page(novelRecordJson(later))).changes.single())
        // A file this version cannot take is passed over, and the record kept.
        val odd = novelRecordJson(record).toString().replace("\"size\":${bytes.size}", "\"size\":0")
        assertEquals(bare, readPull(page(Json.parseToJsonElement(odd).jsonObject)).changes.single())
    }

    @Test fun aRefusedFileComesWithItsDetail() {
        val answer = readPush(
            Json.parseToJsonElement(
                """{"results":[{"rejected":{"reason":"id_mismatch","detail":"file_missing"}},""" +
                    """{"rejected":{"reason":"quota_exceeded","quotaCode":"book_storage","detail":"book_storage"}},""" +
                    """{"rejected":{"reason":"id_mismatch"}}],"serverTime":"2026-12-01T12:00:00Z"}""",
            ).jsonObject,
        )
        assertEquals(
            listOf(
                EditResult.Rejected(Rejection.ID_MISMATCH, detail = "file_missing"),
                EditResult.Rejected(Rejection.QUOTA_EXCEEDED, detail = "book_storage", quotaCode = "book_storage"),
                EditResult.Rejected(Rejection.ID_MISMATCH),
            ),
            answer.results,
        )
        val reasons = answer.results.map { BookFileRefusal.of(novelId, file, it as EditResult.Rejected)?.reason }
        assertEquals(listOf(BookFileRefusal.Reason.FILE_MISSING, BookFileRefusal.Reason.STORAGE_EXCEEDED, null), reasons)
        for ((detail, reason) in listOf(
            "invalid_file" to BookFileRefusal.Reason.INVALID_FILE, "file_blocked" to BookFileRefusal.Reason.FILE_BLOCKED,
            "book_locker_unavailable" to BookFileRefusal.Reason.LOCKER_UNAVAILABLE, "from_a_later_service" to BookFileRefusal.Reason.OTHER,
        )) {
            assertEquals(reason, BookFileRefusal.of(novelId, file, EditResult.Rejected(Rejection.ID_MISMATCH, detail = detail))!!.reason)
        }
    }

    @Test fun onlyTheExplicitTrialStatusLabelsTheSameStorageLimitAsATrial() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, NoFiles)
        val usage = """"usage":{"novels":1,"chapterStates":2,"categories":3,"sources":4,"devices":5}"""
        for (status in listOf("trialing", "active", "other", null)) {
            val billing = status?.let { ""","billingStatus":"$it"""" }.orEmpty()
            wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":500000000$billing}}""")
            val result = locker.status()
            assertEquals(status == "trialing", result.trial)
            assertNull(result.trialEndsAt)
        }
        // Trial end date is exposed only for non-free trialing accounts.
        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":500000000,"plan":"plus","billingStatus":"trialing","currentPeriodEnd":"2027-01-14T04:26:00Z"}}""")
        val trialing = locker.status()
        assertTrue(trialing.trial)
        assertEquals("2027-01-14T04:26:00Z", trialing.trialEndsAt)

        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":500000000,"plan":"free","billingStatus":"trialing","currentPeriodEnd":"2027-01-14T04:26:00Z"}}""")
        val free = locker.status()
        assertFalse(free.trial)
        assertNull(free.trialEndsAt)

        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":0,"bookStorageLimitBytes":500000000,"plan":"plus","billingStatus":"active","currentPeriodEnd":"2027-01-14T04:26:00Z"}}""")
        val active = locker.status()
        assertFalse(active.trial)
        assertNull(active.trialEndsAt)
    }

    @Test fun theAccountSaysWhetherTheLockerTakesFiles() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, NoFiles)
        val usage = """"usage":{"novels":1,"chapterStates":2,"categories":3,"sources":4,"devices":5}"""
        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":4200000,"bookStorageLimitBytes":100000000}}""")
        assertEquals(BookLockerStatus(true, 4_200_000, 100_000_000), locker.status())
        assertEquals("https://sync.example/v1/account", wire.requests.last().url)
        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":false,"bookBytes":0,"bookStorageLimitBytes":100000000}}""")
        assertFalse(locker.status().enabled)
        // A service from before the Book Locker.
        wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage}}""")
        assertEquals(BookLockerStatus(false), locker.status())
        val summary = HttpAccountRemote("https://sync.example", { "tok" }, wire).run {
            wire.answer("""{"account":{"status":"active","createdAt":"2026-12-01T00:00:00Z",$usage,"bookLockerEnabled":true,"bookBytes":5}}""")
            getAccount()
        }
        assertEquals(true, summary.bookLockerEnabled)
        assertEquals(5L, summary.bookBytes)
        assertNull(summary.bookStorageLimitBytes)
        assertTrue(BookLockerStatus(true, 10, 20).fits(10))
        assertFalse(BookLockerStatus(true, 10, 20).fits(11))
        assertTrue(BookLockerStatus(true).fits(LocalBooks.MAX_FILE_SIZE))
    }

    // ---- Upload ----

    @Test fun importsKeepTheExactRequestAndSourceBooksRequireBothFieldsAndTheFlag() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, NoFiles)
        val fields = """"sha256":"$sha","size":${file.size},"format":"epub","mediaType":"application/epub+zip","fileName":"My Book.epub"}"""
        wire.answer("""{"exists":true}""")
        locker.prepareUpload(file)
        assertEquals("""{"novelId":"$novelId",$fields""", wire.requests.single().body)
        failure<BookLockerUnavailableException> { locker.prepareUpload(42, "/book", file, SyncFeatures()) }
        assertEquals(1, wire.requests.size)
        val source = SyncIds.novelId(42, "/book")
        wire.answer("""{"exists":true}""")
        assertFalse(locker.upload(42, "/book", file, SyncFeatures(sourceBookFiles = true)) { error("exists") })
        assertEquals("""{"novelId":"$source","sourceId":"42","novelUrl":"/book",$fields""", wire.requests.last().body)
        wire.answer("""{"reason":"file_changed"}""", 409)
        failure<BookFileChangedException> { locker.deleteFile(source, sha) }
        assertEquals("https://sync.example/v1/books/$source/file?expectedSha256=$sha", wire.requests.last().url)
    }

    @Test fun aFileTheLockerHoldsIsNotUploadedAgain() = runBlocking {
        val wire = Wire()
        val files = Files()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, files)
        wire.answer("""{"exists":true}""")
        assertFalse(locker.upload(file) { error("Opened a file the locker holds") })
        val request = wire.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://sync.example/v1/books/upload", request.url)
        assertEquals("Bearer tok", request.headers["authorization"])
        assertEquals(
            Json.parseToJsonElement(
                """{"novelId":"$novelId","sha256":"$sha","size":${bytes.size},"format":"epub","mediaType":"application/epub+zip","fileName":"My Book.epub"}""",
            ),
            Json.parseToJsonElement(request.body!!),
        )
        assertTrue(files.puts.isEmpty())
    }

    @Test fun anUploadSendsExactlyTheSignedHeadersAndNeverTheToken() = runBlocking {
        val wire = Wire()
        val files = Files()
        val locker = HttpBookLocker("https://sync.example", { "secret-token" }, wire, files)
        val signed = mapOf(
            "Content-Length" to bytes.size.toString(), "Content-Type" to "application/epub+zip",
            "x-amz-checksum-sha256" to LocalBooks.checksumHeader(sha),
        )
        wire.answer(
            """{"exists":false,"uploadUrl":"https://store.example/pending/a?X-Amz-Signature=abc","expiresAt":"2026-12-01T12:15:00Z",""" +
                """"requiredHeaders":${Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), JsonObject(signed.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))}}""",
        )
        assertTrue(locker.upload(file) { ByteArrayInputStream(bytes) })
        val put = files.puts.single()
        assertEquals("https://store.example/pending/a?X-Amz-Signature=abc", put.url)
        assertEquals(signed, put.headers)
        assertFalse(put.headers.keys.any { it.equals("authorization", ignoreCase = true) })
        assertFalse(put.headers.values.any { "secret-token" in it })
        assertEquals(bytes.size.toLong(), put.length)
        assertArrayEquals(bytes, put.body)

        // The store refused it.
        wire.answer("""{"exists":false,"uploadUrl":"https://store.example/p","requiredHeaders":{}}""")
        files.putStatus = 400
        val refused = failure<BookTransferException> { locker.upload(file) { ByteArrayInputStream(bytes) } }
        assertEquals(400, refused.status)
        // With no headers given, it sends the three the store checks.
        assertEquals(signed, files.puts.last().headers)
    }

    @Test fun anUploadAddressThatIsNotHttpsIsRefused() = runBlocking {
        val wire = Wire()
        val files = Files()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, files)
        for (address in listOf("http://store.example/p", "http://127.0.0.1:9000/p", "ftp://store.example/p", "https://user:pw@store.example/p", "memory://PUT/p")) {
            wire.answer("""{"exists":false,"uploadUrl":"$address"}""")
            val refused = failure<SyncRemoteException> { locker.upload(file) { ByteArrayInputStream(bytes) } }
            assertEquals(address, RemoteFailure.UNAVAILABLE, refused.failure)
        }
        assertTrue(files.puts.isEmpty())
    }

    @Test fun theLockersErrorsAreTyped() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, Files())
        wire.answer("""{"__type":"BookStorageExceededException","message":"Full","bookBytes":99000000,"bookStorageLimitBytes":100000000}""", 402)
        val full = failure<BookStorageExceededException> { locker.upload(file) { ByteArrayInputStream(bytes) } }
        assertEquals(99_000_000L, full.bookBytes)
        assertEquals(100_000_000L, full.bookStorageLimitBytes)
        wire.answer("""{"__type":"grimoire#BookFileBlockedException","message":"Taken down","novelId":"$novelId"}""", 403)
        assertEquals(novelId, failure<BookFileBlockedException> { locker.prepareUpload(file) }.novelId)
        wire.answer("""{"__type":"BookLockerUnavailableException","message":"No storage"}""", 503)
        failure<BookLockerUnavailableException> { locker.prepareUpload(file) }
        wire.answer("""{"message":"Payment"}""", 402)
        assertNull(failure<BookStorageExceededException> { locker.prepareUpload(file) }.bookBytes)
        // PlanLimitException(book_storage) and ServiceQuotaExceededException(book_storage) also surface as BookStorageExceededException.
        wire.answer("""{"__type":"PlanLimitException","reason":"book_storage","message":"Full","bookBytes":95000000,"bookStorageLimitBytes":100000000}""", 402)
        val planFull = failure<BookStorageExceededException> { locker.prepareUpload(file) }
        assertEquals(95_000_000L, planFull.bookBytes)
        assertEquals(100_000_000L, planFull.bookStorageLimitBytes)
        wire.answer("""{"__type":"ServiceQuotaExceededException","quotaCode":"book_storage","message":"Full","bookBytes":98000000,"bookStorageLimitBytes":100000000}""", 402)
        val quotaFull = failure<BookStorageExceededException> { locker.prepareUpload(file) }
        assertEquals(98_000_000L, quotaFull.bookBytes)
        assertEquals(100_000_000L, quotaFull.bookStorageLimitBytes)
        assertNull(quotaFull.pause)
        wire.answer("""{"quotaCode":"book_storage","bookStorageLimitBytes":0}""", 402)
        assertEquals(SyncPause.PLAN_ENDED, failure<BookStorageExceededException> { locker.prepareUpload(file) }.pause)
        wire.answer("""{"quotaCode":"devices"}""", 402)
        wire.answer("{}", 503)
        assertEquals(SyncPause.UNKNOWN, failure<SyncRemoteException> { locker.prepareUpload(file) }.pause)
        // PlanLimitException(device_limit) on upload is not storage-full: it falls through to SyncRemoteException(QUOTA_EXCEEDED).
        wire.answer("""{"__type":"PlanLimitException","reason":"device_limit","message":"Device limit"}""", 402)
        val deviceLimit = failure<SyncRemoteException> { locker.prepareUpload(file) }
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, deviceLimit.failure)
        assertEquals("device_limit", deviceLimit.quotaCode)
        // Bare HTTP 402 on download/delete is not misread as storage-full: it falls through to QUOTA_EXCEEDED.
        wire.answer("""{"message":"Payment"}""", 402)
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failure<SyncRemoteException> { locker.prepareDownload(novelId) }.failure)
        wire.answer("""{"message":"Payment"}""", 402)
        assertEquals(RemoteFailure.QUOTA_EXCEEDED, failure<SyncRemoteException> { locker.deleteFile(novelId) }.failure)
        // What every request shares stays as it was.
        wire.answer("""{"__type":"AccessDeniedException","reason":"account_deleting","message":"Deleting"}""", 403)
        assertEquals(RemoteFailure.ACCOUNT_DELETING, failure<SyncRemoteException> { locker.prepareUpload(file) }.failure)
        wire.answer("""{"message":"Busy"}""", 503)
        assertEquals(RemoteFailure.UNAVAILABLE, failure<SyncRemoteException> { locker.prepareUpload(file) }.failure)
    }

    @Test fun aTokenRefusedOnceIsRefreshedForTheLocker() = runBlocking {
        val wire = Wire()
        val asked = ArrayList<Boolean>()
        val locker = HttpBookLocker("https://sync.example", { force -> asked += force; if (force) "new" else "old" }, wire, Files())
        wire.answer("""{"__type":"AccessDeniedException","reason":"unauthenticated","message":"Expired"}""", 401)
        wire.answer("""{"exists":true}""")
        assertEquals(BookUpload.Exists, locker.prepareUpload(file))
        assertEquals(listOf(false, true), asked)
        assertEquals("Bearer new", wire.requests.last().headers["authorization"])
    }

    // ---- Download ----

    @Test fun aDownloadIsCheckedBeforeItTakesItsPlace() = runBlocking {
        val wire = Wire()
        val files = Files()
        val locker = HttpBookLocker("https://sync.example", { "secret-token" }, wire, files)
        val target = folder.root.resolve("books/$sha.epub")
        wire.answer(download("https://store.example/live/a?sig=1"))
        files.body = bytes
        assertEquals(file, locker.download(novelId, target, expected = file))
        assertArrayEquals(bytes, target.readBytes())
        assertEquals("https://sync.example/v1/books/$novelId/download", wire.requests.last().url)
        assertEquals("GET", wire.requests.last().method)
        assertEquals(listOf("https://store.example/live/a?sig=1"), files.gets)
        assertEquals(listOf(target.name), target.parentFile.list()!!.toList())

        // Other bytes than the file's: the copy here stays as it was, and nothing is left behind.
        val other = bytes.copyOf().also { it[0] = 'X'.code.toByte() }
        for ((body, length) in listOf(other to null, bytes + 0x21.toByte() to null, bytes.copyOf(3) to null, bytes to 999L)) {
            wire.answer(download("https://store.example/live/a"))
            files.body = body
            files.length = length
            failure<BookFileMismatchException> { locker.download(novelId, target) }
            assertArrayEquals(bytes, target.readBytes())
            assertEquals(listOf(target.name), target.parentFile.list()!!.toList())
        }
        files.length = null

        // The store failed.
        wire.answer(download("https://store.example/live/a"))
        files.body = bytes
        files.getStatus = 403
        assertEquals(403, failure<BookTransferException> { locker.download(novelId, target) }.status)
        files.getStatus = 200
        files.fail = true
        wire.answer(download("https://store.example/live/a"))
        assertNull(failure<BookTransferException> { locker.download(novelId, target) }.status)
        files.fail = false

        // The device could not write it, which says nothing of the network.
        wire.answer(download("https://store.example/live/a"))
        val noFolder = folder.newFile("taken").resolve("book.epub")
        failure<BookNotWrittenException> { locker.download(novelId, noFolder) }

        // Not the file asked for, or not of this novel.
        wire.answer(download("https://store.example/live/a"))
        failure<BookFileMismatchException> { locker.download(novelId, target, expected = file.copy(size = 1)) }
        wire.answer(download("https://store.example/live/a"))
        failure<BookFileMismatchException> { locker.download(SyncIds.novelId(-1, "txt:sha256:$sha"), target) }
        // Not over HTTPS: nothing is fetched.
        val fetched = files.gets.size
        wire.answer(download("http://store.example/live/a"))
        assertEquals(RemoteFailure.UNAVAILABLE, failure<SyncRemoteException> { locker.download(novelId, target) }.failure)
        assertEquals(fetched, files.gets.size)
    }

    /** Wi-Fi can go between the two. */
    @Test fun aDownloadAsksRightBeforeEachOfItsRequests() = runBlocking {
        val wire = Wire()
        val files = Files()
        val locker = HttpBookLocker("https://sync.example", { "secret-token" }, wire, files)
        val target = folder.root.resolve("books/$sha.epub")
        files.body = bytes
        wire.answer(download("https://store.example/live/a"))
        val asked = ArrayList<Pair<Int, Int>>()
        locker.download(novelId, target, file) { asked += wire.requests.size to files.gets.size }
        assertEquals(listOf(0 to 0, 1 to 0), asked)

        wire.answer(download("https://store.example/live/a"))
        failure<IllegalStateException> { locker.download(novelId, target, file) { check(wire.requests.size < 2) } }
        assertEquals("The address came, and no byte", 2 to 1, wire.requests.size to files.gets.size)
        failure<IllegalStateException> { locker.download(novelId, target, file) { error("Mobile data") } }
        assertEquals(2, wire.requests.size)
    }

    @Test fun aDownloadsErrorsAreTyped() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, Files())
        val target = folder.root.resolve("x.epub")
        wire.answer("""{"__type":"BookNotFoundException","message":"None","novelId":"$novelId"}""", 404)
        assertEquals(novelId, failure<BookNotFoundException> { locker.download(novelId, target) }.novelId)
        wire.answer("""{"__type":"BookFileBlockedException","message":"Taken down","novelId":"$novelId"}""", 403)
        failure<BookFileBlockedException> { locker.download(novelId, target) }
        wire.answer("""{"__type":"BookLockerUnavailableException","message":"No storage"}""", 503)
        failure<BookLockerUnavailableException> { locker.download(novelId, target) }
        assertFalse(target.exists())
    }

    // ---- Delete ----

    @Test fun deletingFromTheCloudReturnsTheNovelWithoutItsFile() = runBlocking {
        val wire = Wire()
        val locker = HttpBookLocker("https://sync.example", { "tok" }, wire, Files())
        val record = SyncRecord.Novel(novelId, -1, url, true, 1, NovelSnapshot("My Book"), seq = 9, hlc = Hlc(1_700_000_000_000, 0, "server"))
        wire.answer("""{"novel":${novelRecordJson(record)},"bookBytes":0}""")
        assertEquals(DeletedBookFile(record, 0), locker.deleteFile(novelId))
        assertEquals("DELETE", wire.requests.last().method)
        assertEquals("https://sync.example/v1/books/$novelId/file", wire.requests.last().url)
        wire.answer("""{"__type":"BookNotFoundException","message":"None","novelId":"$novelId"}""", 404)
        failure<BookNotFoundException> { locker.deleteFile(novelId) }
        Unit
    }

    // ---- Over the network, on loopback ----

    @Test fun theJdkTransportMovesTheBytesWithOnlyTheSignedHeaders() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = ArrayList<Pair<Map<String, String>, ByteArray>>()
        server.createContext("/v1/books/upload") { exchange ->
            val base = "http://127.0.0.1:${server.address.port}"
            val body = """{"exists":false,"uploadUrl":"$base/store/a?sig=1","requiredHeaders":""" +
                """{"Content-Length":"${bytes.size}","Content-Type":"application/epub+zip","x-amz-checksum-sha256":"${LocalBooks.checksumHeader(sha)}"}}"""
            exchange.respond(200, body.toByteArray())
        }
        server.createContext("/v1/books/$novelId/download") { exchange ->
            val base = "http://127.0.0.1:${server.address.port}"
            exchange.respond(200, """{"downloadUrl":"$base/store/a?sig=2","expiresAt":"2026-12-01T12:15:00Z","file":${novelFileJson(file)}}""".toByteArray())
        }
        server.createContext("/store/a") { exchange ->
            if (exchange.requestMethod == "PUT") {
                received += exchange.requestHeaders.mapValues { it.value.joinToString(",") } to exchange.requestBody.readBytes()
                exchange.respond(200, ByteArray(0))
            } else {
                assertNull(exchange.requestHeaders.getFirst("Authorization"))
                exchange.respond(200, bytes)
            }
        }
        server.start()
        try {
            val locker = HttpBookLocker("http://127.0.0.1:${server.address.port}", { "secret-token" }, UrlTransport(), JdkBookFileTransport())
            assertTrue(locker.upload(file) { ByteArrayInputStream(bytes) })
            val (headers, body) = received.single()
            assertArrayEquals(bytes, body)
            assertEquals(bytes.size.toString(), headers["Content-length"])
            assertEquals("application/epub+zip", headers["Content-type"])
            assertEquals(LocalBooks.checksumHeader(sha), headers["X-amz-checksum-sha256"])
            assertFalse(headers.keys.any { it.equals("authorization", ignoreCase = true) })
            val target = folder.root.resolve("downloaded.epub")
            assertEquals(file, locker.download(novelId, target))
            assertArrayEquals(bytes, target.readBytes())
        } finally {
            server.stop(0)
        }
        // A locker on another host never takes plain HTTP for a file.
        assertFalse(SyncUrls.isPresignedUrl("http://127.0.0.1/a"))
        assertTrue(SyncUrls.isPresignedUrl("http://127.0.0.1/a", allowLoopbackHttp = true))
        assertFalse(SyncUrls.isPresignedUrl("http://store.example/a", allowLoopbackHttp = true))
        assertTrue(SyncUrls.isPresignedUrl("https://store.example/a?X-Amz-Signature=1&b=2"))
        assertFalse(SyncUrls.isPresignedUrl("https://store.example/a#f"))
        assertFalse(SyncUrls.isPresignedUrl("https://store.example/" + "a".repeat(4096)))
    }

    // ---- Helpers ----

    private fun download(address: String) =
        """{"downloadUrl":"$address","expiresAt":"2026-12-01T12:15:00Z","file":${novelFileJson(file)}}"""

    private fun page(record: JsonObject): JsonObject = Json.parseToJsonElement(
        """{"changes":[{"novel":$record}],"cursor":"c1.1.1","upToDate":true,"serverTime":"2026-12-01T12:00:00Z"}""",
    ).jsonObject

    private inline fun <reified T : Exception> failure(noinline block: suspend () -> Unit): T = try {
        runBlocking { block() }
        throw AssertionError("No failure")
    } catch (failure: Exception) {
        failure as? T ?: throw AssertionError("Expected ${T::class.simpleName}, got $failure", failure)
    }

    private fun com.sun.net.httpserver.HttpExchange.respond(status: Int, body: ByteArray) {
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.use { it.write(body) } else close()
    }

    private class Wire : SyncTransport {
        val requests = ArrayList<SyncHttpRequest>()
        private val answers = ArrayDeque<SyncHttpResponse>()

        fun answer(body: String, status: Int = 200) = answers.addLast(SyncHttpResponse(status, body))

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            requests += request
            return answers.removeFirst()
        }
    }

    private class Put(val url: String, val headers: Map<String, String>, val length: Long, val body: ByteArray)

    private class Files : BookFileTransport {
        val puts = ArrayList<Put>()
        val gets = ArrayList<String>()
        var putStatus = 200
        var getStatus = 200
        var body = ByteArray(0)
        var length: Long? = null
        var fail = false

        override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int {
            puts += Put(url, headers, length, body().use { it.readBytes() })
            return putStatus
        }

        override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T {
            gets += url
            if (fail) throw IOException("No answer")
            return read(getStatus, length, ByteArrayInputStream(body))
        }
    }

    private object NoFiles : BookFileTransport {
        override suspend fun put(url: String, headers: Map<String, String>, length: Long, body: () -> InputStream): Int = error("No file moves")
        override suspend fun <T> get(url: String, read: suspend (status: Int, length: Long?, body: InputStream) -> T): T = error("No file moves")
    }
}
