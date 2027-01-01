package io.grimoire.app.data.sync

import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.addressesOf
import io.grimoire.app.data.book.bookOf
import io.grimoire.app.data.book.hasLastingAddress
import io.grimoire.app.data.book.sourceChapterPlace
import io.grimoire.app.data.book.story
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.reading.ContinueResets
import io.grimoire.app.data.reading.resolveResume
import io.grimoire.app.data.reading.selectContinueChapter
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.LocalBooks
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.RecordKind
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.queueAt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.Random

/**
 * The two-device timelines of the shared Continue rule, through the Android mirror and runner.
 * Desktop runs the same file.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class ContinueSyncVectorsTest(
    private val name: String, private val vector: JsonObject, private val book: JsonObject, private val kind: Kind,
) {
    /** A novel of a website, an imported book, or an EPUB from a source: at its old chapter numbers until it moves. */
    enum class Kind { WEB, IMPORTED, EPUB }

    /** Before which step each device gives the chapters of an EPUB their lasting addresses. -1 is before all, null is never. */
    private var moves = mapOf<String, Int?>()
    private val imported = kind == Kind.IMPORTED
    private val epub by lazy { bookOf(*Array(book.getValue("chapters").jsonPrimitive.int) { story("Chapter ${it + 1}", "What chapter ${it + 1} tells") }) }
    private val file by lazy { addressesOf(epub) }

    private val clock = TestClock()
    private val start = clock.now
    private val service = Service()
    private val url = if (imported) "txt:sha256:" + "a".repeat(64) else book.getValue("url").jsonPrimitive.content
    private val source = if (imported) LOCAL_SOURCE_ID else SOURCE
    private val novelId = SyncIds.novelId(if (imported) LocalBooks.SOURCE_ID else SOURCE, url)
    private fun chapterUrl(c: Int, moved: Boolean = true) = when (kind) {
        Kind.WEB -> "/c/$c"
        Kind.IMPORTED -> "$url/$c"
        Kind.EPUB -> if (moved) file.addresses[c - 1] else "$url/${c - 1}"
    }
    private fun isLasting(resume: SyncRecord.Resume) = file.addresses.any { SyncIds.chapterId(novelId, it) == resume.chapterId }
    private fun chapterAt(url: String): Int =
        if (kind == Kind.EPUB) sourceChapterPlace(this.url, url)?.let { it + 1 } ?: (file.addresses.indexOf(url) + 1) else url.substringAfterLast('/').toInt()

    /** Stands in for the service: the last writer of each field wins, by its clock. */
    private inner class Service : SyncRemote {
        val records = HashMap<RecordRef, SyncRecord>()
        private var seq = 0L
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        val pushed = ArrayList<SyncEdit>()

        /** An earlier version sends: all it says carries the time it is sent at. */
        var stamped = false

        /** What the others sent has not arrived where a device looks. */
        var apart = false

        /** Whether what [edit] says of this [field] is later than what the account has. */
        private fun isLater(edit: SyncEdit, field: String, hlc: Hlc): Boolean {
            val old = stamps[edit.target to field]
            return (old == null || hlc >= old).also { if (it) stamps[edit.target to field] = hlc }
        }

        private fun answer(edit: SyncEdit, hlc: Hlc): SyncRecord {
            val record = when (edit) {
                is SyncEdit.PutNovel -> {
                    val old = records[edit.target] as? SyncRecord.Novel
                        ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                    val moved = edit.membership != null && edit.membership!!.inLibrary != old.inLibrary
                    old.copy(
                        inLibrary = edit.membership?.inLibrary ?: old.inLibrary,
                        membershipRevision = old.membershipRevision + if (moved) 1 else 0,
                        snapshot = edit.snapshot ?: old.snapshot, seq = ++seq, hlc = hlc,
                    )
                }
                is SyncEdit.PutChapterState -> {
                    val old = records[edit.target] as? SyncRecord.ChapterState
                    val label = (edit.chapterTitle != null || edit.chapterNumber != null) && isLater(edit, "label", hlc)
                    val read = edit.read?.takeIf { isLater(edit, "read", hlc) }
                    val progress = edit.progress?.takeIf { isLater(edit, "progress", hlc) }
                    SyncRecord.ChapterState(
                        edit.chapterId, edit.novelId, edit.chapterUrl, read?.read ?: old?.read ?: false,
                        listOfNotNull(old?.firstReadAt, edit.firstReadAt).minOrNull(), progress ?: old?.progress,
                        ++seq, listOfNotNull(old?.hlc, hlc).max(),
                        if (label) edit.chapterTitle else old?.chapterTitle,
                        if (label) edit.chapterNumber else old?.chapterNumber,
                    )
                }
                is SyncEdit.PutResume -> {
                    (records[edit.target] as? SyncRecord.Resume)?.takeIf { it.hlc > hlc }?.let { return it }
                    SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, hlc, edit.chapterTitle, edit.chapterNumber)
                }
                else -> error("Not part of these timelines: $edit")
            }
            records[record.ref] = record
            return record
        }

        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
            pushed += edits.map { it.edit }
            return PushResponse(edits.mapIndexed { n, it ->
                EditResult.Accepted(EditResult.Outcome.APPLIED, answer(it.edit, if (stamped) Hlc(clock.now, n, it.hlc.deviceId) else it.hlc))
            }, clock.now)
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val after = cursor?.toLong() ?: 0
            if (apart) return PullResponse(emptyList(), after.toString(), true, clock.now)
            val changes = records.values.filter { it.seq > after }.sortedBy { it.seq }
            return PullResponse(changes, (changes.lastOrNull()?.seq ?: after).toString(), true, clock.now)
        }
    }

    private inner class Device(val name: String, private val test: TestScope, private val chapters: Int) {
        val install = LibraryInstall(service, Random(name.length.toLong()), Random(name.length + 1L), clock = clock)
        init { ContinueResets.install(install.database.sql) }
        private var runner = runner()
        private var signedIn = false
        var moved = false
            private set

        /** It is at the old numbers and has heard of something at a lasting address, which says nothing to it yet. */
        var behind = false
        fun address(c: Int) = chapterUrl(c, moved)

        /** It moved then, and has not synced since with the book in its library: it does not show yet what the other one read. */
        var unshown = false

        /** What the app does in the background, or once the book is here. */
        fun move() {
            moved = true
            unshown = behind
            behind = false
            val row = install.long("SELECT id FROM novels WHERE url = ?", url) ?: return
            install.download(NovelEntity(id = row, sourceId = source, url = url, title = "Vectors"), epub, file, move = true)
        }

        private fun runner() = SyncRunner(
            install.database, test.backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { service },
            clock = clock, random = Random(name.length + 7L), sourcePackageFor = { if (it == LOCAL_SOURCE_ID) LOCAL_PKG else "source" },
        ) { "installation of $name" }

        val novel: Long get() = install.long("SELECT id FROM novels WHERE url = ?", url)!!

        fun signIn() {
            signedIn = true
            test.startSync()
        }

        private fun TestScope.startSync() {
            backgroundRun { runner.start(SyncConnection(SyncSession("owner", "https://sync.test") { "token" })) }
        }

        private fun TestScope.backgroundRun(block: suspend () -> Unit) {
            var failure: Throwable? = null
            var done = false
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    block()
                } catch (e: Throwable) {
                    failure = e
                }
                done = true
            }
            runCurrent()
            failure?.let { throw it }
            check(done) { "Still waiting: ${runner.status.value}" }
        }

        fun sync() {
            if (!signedIn) return
            check(runner.syncNow())
            test.runCurrent()
            check(runner.status.value is SyncStatus.Synced) { "$name: ${runner.status.value}" }
        }

        /** Pulls without sending. The runner sends what waits right after its fetches, so this is the engine's. */
        fun fetch() = test.run { backgroundRun { if (signedIn) checkNotNull(install.engine.fetch()) } }

        fun signOut() {
            test.run { backgroundRun { runner.leave() } }
            signedIn = false
        }

        fun restart() {
            test.run { backgroundRun { runner.stop() } }
            runner = runner()
            test.run { startSync() }
        }

        fun collect() = install.sync { }

        /** Stores the book and its chapters, outside the library unless [inLibrary]. */
        fun store(inLibrary: Boolean) {
            val row = install.long("SELECT id FROM novels WHERE url = ?", url)
                ?: install.save(NovelEntity(sourceId = source, url = url, title = "Vectors", favorite = inLibrary))
            if (kind != Kind.EPUB) list(row, chapters)
            else if (install.long("SELECT 1 FROM chapters WHERE novelId = ?", row) == null) {
                install.numbered(NovelEntity(id = row, sourceId = source, url = url, title = "Vectors"), epub)
                if (moved) move()
            }
        }

        fun list(row: Long, count: Int) {
            for (c in 1..count) {
                if (install.long("SELECT id FROM chapters WHERE novelId = ? AND url = ?", row, address(c)) == null) {
                    install.save(ChapterEntity(novelId = row, url = address(c), name = "Chapter $c", chapterNumber = c.toFloat()))
                }
            }
        }

        /** Puts the book in the library, for the first time or again. */
        fun add() {
            store(inLibrary = true)
            install.exec("UPDATE novels SET favorite = 1 WHERE id = ?", novel)
        }

        /** What the Continue button opens on this device. */
        fun continues(): Int? {
            var chosen: String? = null
            test.run {
                backgroundRun {
                    val target = runner.resumeTargetFor(source, url)
                    val rows = install.database.sql.query(
                        "SELECT id, url, chapterNumber, read, readProgress, firstReadAt FROM chapters WHERE novelId = ? ORDER BY chapterNumber, id",
                        listOf(novel),
                    ) {
                        ChapterEntity(
                            id = it.long(0)!!, novelId = novel, url = it.text(1)!!, name = "", chapterNumber = it.double(2)!!.toFloat(),
                            read = it.long(3) != 0L, readProgress = it.double(4)!!.toFloat(), firstReadAt = it.long(5),
                        )
                    }
                    val last = install.database.sql.query(
                        "SELECT chapterUrl, openedAt FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC LIMIT 1",
                        listOf(novel),
                    ) { it.text(0)!! to it.long(1)!! }.firstOrNull()
                    val resume = resolveResume(
                        source, url, rows, last?.first, last?.second, target?.resume,
                        preferSyncedResume = target?.preferOverHistory == true,
                        fallbackSyncedChapterUrl = target?.fallbackChapterUrl, fallbackSyncedOpenedAt = target?.fallbackOpenedAt,
                        timing = ContinueResets.times(install.database.sql, novel, source, url, now = clock.now),
                    )
                    chosen = selectContinueChapter(rows, resume)?.url
                }
            }
            return chosen?.let(::chapterAt)
        }

        fun history(): List<Int> = install.database.sql.query(
            "SELECT chapterUrl FROM reading_history WHERE novelId = ? ORDER BY openedAt DESC, id DESC", listOf(novel),
        ) { chapterAt(it.text(0)!!) }

        /** As the app does it when the reader marks a chapter unread. It keeps the time of the tap while sync is on. */
        fun unread(c: Int) {
            val sql = install.database.sql
            val chapter = install.long("SELECT id FROM chapters WHERE novelId = ? AND url = ?", novel, address(c))!!
            install.exec("UPDATE chapters SET read = 0, readProgress = 0 WHERE id = ?", chapter)
            install.exec("DELETE FROM read_requests WHERE chapterId = ?", chapter)
            install.exec("INSERT INTO read_requests (chapterId, read, at) SELECT ?, 0, ? WHERE EXISTS (SELECT 1 FROM sync_state)", chapter, clock.now)
            ContinueResets.remember(sql, novel, clock.now)
        }

        fun finished(c: Int) = install.long("SELECT read FROM chapters WHERE novelId = ? AND url = ?", novel, address(c)) == 1L

        fun place(c: Int): Double? = install.database.sql.query(
            "SELECT readProgress FROM chapters WHERE novelId = ? AND url = ?", listOf(novel, address(c)),
        ) { it.double(0) }.single()

        fun held(): Int = install.long("SELECT COUNT(*) FROM chapter_holds WHERE kind = 'OUT' AND reason != 'DISPLACED'")!!.toInt()

        /** The service refused the claim that waits. */
        fun reject() = install.sync {
            val claims = queued(0, 100).filter { it.edit is SyncEdit.PutResume }
            check(claims.isNotEmpty()) { "$name has no claim to refuse" }
            claims.forEach { replace(it.copy(rejection = Rejection.OTHER)) }
        }

        /** Holds a claim of [chapter], made at [openedAt], until its link is verified. */
        fun hold(chapter: Int, openedAt: Long) {
            install.exec(
                "INSERT OR REPLACE INTO chapter_addresses VALUES (?, ?, 0, ?, 0, NULL, 0, 1, 0, 0, 0)", SOURCE, url, address(chapter),
            )
            val id = novelId
            install.sync {
                val edit = SyncEdit.PutResume(
                    id, SyncIds.chapterId(id, address(chapter)), chapterTitle = "Chapter $chapter", chapterNumber = chapter.toDouble(),
                )
                queueAt(edit, Hlc(openedAt, 0, state()!!.deviceId), openedAt)
            }
            install.sync { install.mirror.recheckChapters(install.database.sql, this, queued(0, 100)) }
            check(held() == 1) { "$name did not hold the claim" }
        }
    }

    @Test fun timeline() {
        if (kind != Kind.EPUB) return play(emptyMap())
        // The move changes nothing of what Continue opens, whenever it comes: on one device beside an old one, and on both.
        val last = vector.getValue("steps").jsonArray.size
        val plans = listOf(-1 to -1, null to null) + (0 until last).flatMap { listOf(it to null, null to it, it to -1, -1 to it, it to it) }
        val failures = plans.mapNotNull { (phone, desktop) ->
            runCatching { ContinueSyncVectorsTest(name, vector, book, kind).play(mapOf("phone" to phone, "desktop" to desktop)) }
                .exceptionOrNull()?.let { "phone moves at $phone, desktop at $desktop: ${it.message}" }
        }
        assertEquals("${failures.size} of ${plans.size}\n" + failures.take(60).joinToString("\n"), 0, failures.size)
    }

    private fun play(moves: Map<String, Int?>) = runTest {
        this@ContinueSyncVectorsTest.moves = moves
        val listed = vector["chapters"]?.jsonObject
        val devices = listOf("phone", "desktop").associateWith { name ->
            Device(name, this, listed?.get(name)?.jsonPrimitive?.int ?: book.getValue("chapters").jsonPrimitive.int)
        }
        for ((name, device) in devices) if (moves[name] == -1) device.move()
        // Both devices add the book and sync once, unless the case says who has it from the start. A device in
        // `outside` stores it without adding it, and syncs before the account has it.
        val library = vector["library"]?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf("phone", "desktop")
        val outside = vector["outside"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        // One in `signedOut` has the book in its library and has never signed in.
        val signedOut = vector["signedOut"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        for ((name, device) in devices.entries.sortedBy { it.key !in outside }) {
            clock.now += 1
            when {
                name in signedOut -> device.store(inLibrary = true)
                name in outside -> {
                    device.store(inLibrary = false)
                    device.signIn()
                }
                name !in library -> device.signIn()
                name == "desktop" && "phone" in library && "phone" !in outside -> {
                    device.signIn()
                    device.add()
                }
                else -> {
                    device.add()
                    device.signIn()
                }
            }
            device.sync()
        }

        var at = 0L
        val opened = HashMap<String, Long>()
        val wrong = ArrayList<String>()
        for ((index, element) in vector.getValue("steps").jsonArray.withIndex()) {
            val step = element.jsonObject
            step["at"]?.let { at = it.jsonPrimitive.long }
            clock.now = start + 60_000 + at * 1000
            val action = step.getValue("do").jsonPrimitive.content
            val device = step["device"]?.let { devices.getValue(it.jsonPrimitive.content) }
            val chapter = step["chapter"]?.jsonPrimitive?.int
            val label = "step $index (${device?.name ?: "both"} $action ${chapter ?: ""} at $at)"
            fun expect(what: String, expected: Any?, actual: Any?) {
                if (expected != actual) wrong += "$label: $what is $actual, the file says $expected"
            }
            for ((name, device) in devices) if (moves[name] == index) device.move()
            // What a device does that could not know of the other one's reading is no part of the case any more.
            if (device?.behind == true && action !in setOf("sync", "fetch") || device?.unshown == true && action == "remove") break
            val before = service.pushed.size
            when (action) {
                "open" -> if (step["incognito"]?.jsonPrimitive?.boolean == true) {
                    // The reader keeps no History there; what it saves of the chapter is marked as private.
                    val incognito = IncognitoSwitch(device!!.install.database)
                    incognito.set(true)
                    device.install.exec("UPDATE chapters SET readProgress = 0.3 WHERE novelId = ? AND url = ?", device.novel, device.address(chapter!!))
                    incognito.set(false)
                } else {
                    val chosen = step["chosenBefore"]?.jsonPrimitive?.long ?: 0L
                    device!!.install.open(device.novel, device.address(chapter!!), clock.now - chosen)
                    opened[device.name] = clock.now
                    if (step["unnoted"]?.jsonPrimitive?.boolean == true) device.install.exec("DELETE FROM sync_changes WHERE kind = 'resume'")
                }
                "read" -> for (c in step.getValue("chapters").jsonArray) {
                    // Who reads a finished chapter to its end again was somewhere before that end, and its first read stays.
                    device!!.install.exec(
                        "UPDATE chapters SET readProgress = 0.9 WHERE novelId = ? AND url = ? AND readProgress = 1", device.novel, device.address(c.jsonPrimitive.int),
                    )
                    device.install.exec(
                        "UPDATE chapters SET read = 1, readProgress = 1, firstReadAt = COALESCE(firstReadAt, ?) WHERE novelId = ? AND url = ?",
                        (clock.now / 1000 * 1000).takeIf { step["undated"]?.jsonPrimitive?.boolean != true }, device.novel, device.address(c.jsonPrimitive.int),
                    )
                }
                "unread" -> for (c in step.getValue("chapters").jsonArray) {
                    device!!.unread(c.jsonPrimitive.int)
                }
                "scroll" -> device!!.install.exec(
                    "UPDATE chapters SET readProgress = ? WHERE novelId = ? AND url = ?",
                    step.getValue("fraction").jsonPrimitive.content.toDouble(), device.novel, device.address(chapter!!),
                )
                "list" -> device!!.list(device.novel, step.getValue("chapters").jsonPrimitive.int)
                "add" -> device!!.add()
                "sync" -> device!!.sync()
                "fetch" -> device!!.fetch()
                "collect" -> device!!.collect()
                "reject" -> device!!.reject()
                "hold" -> {
                    val since = step["since"]?.jsonPrimitive?.long?.let { start + 60_000 + it * 1000 } ?: opened.getValue(device!!.name)
                    device!!.hold(chapter!!, since)
                }
                "verified" -> device!!.install.exec("UPDATE chapter_addresses SET verifying = 0")
                "share" -> device!!.install.save(
                    ChapterEntity(novelId = device.novel, url = chapterUrl(chapter!!), name = "Other chapter $chapter", chapterNumber = chapter!!.toFloat()),
                )
                "unshare" -> {
                    device!!.install.exec("DELETE FROM chapters WHERE name = 'Other chapter $chapter'")
                    device.install.exec("UPDATE chapter_addresses SET verifying = 0, doubted = 0")
                }
                "signOut" -> device!!.signOut()
                "signIn" -> {
                    service.stamped = step["stamped"]?.jsonPrimitive?.boolean == true
                    service.apart = step["apart"]?.jsonPrimitive?.boolean == true
                    device!!.signIn()
                    device.sync()
                    service.stamped = false
                    service.apart = false
                }
                "forgetHistory" -> device!!.install.exec("DELETE FROM reading_history")
                "remove" -> device!!.install.exec("UPDATE novels SET favorite = 0 WHERE id = ?", device.novel)
                "undo" -> device!!.install.exec("UPDATE novels SET favorite = 1 WHERE id = ?", device.novel)
                "restart" -> device!!.restart()
                // Android follows the account without a repair run.
                "forgetRepair" -> Unit
                "expect" -> {
                    step["account"]?.let {
                        val id = novelId
                        val place = (service.records[RecordRef(RecordKind.RESUME, id)] as? SyncRecord.Resume)?.chapterId
                        expect("the account's place", it.jsonPrimitive.int, (1..book.getValue("chapters").jsonPrimitive.int + if (kind == Kind.EPUB) 0 else 8).firstOrNull { c ->
                            listOf(true, false).any { moved -> SyncIds.chapterId(id, chapterUrl(c, moved)) == place }
                        })
                    }
                    step["continue"]?.jsonObject?.forEach { (name, c) ->
                        if (devices.getValue(name).let { !it.behind && !it.unshown }) expect("Continue on the $name", c.jsonPrimitive.int, devices.getValue(name).continues())
                    }
                    val on = step["on"]?.jsonArray?.map { it.jsonPrimitive.content }
                    for ((name, device) in devices) if ((on == null || name in on) && !device.behind && !device.unshown) {
                        step["finished"]?.jsonObject?.forEach { (c, finished) ->
                            expect("chapter $c finished on the $name", finished.jsonPrimitive.boolean, device.finished(c.toInt()))
                        }
                        step["place"]?.jsonObject?.forEach { (c, place) ->
                            expect("the place in chapter $c on the $name", place.jsonPrimitive.double, device.place(c.toInt()))
                        }
                    }
                    for (c in step["finished"]?.jsonObject?.keys.orEmpty() + step["place"]?.jsonObject?.keys.orEmpty()) {
                        // Under its lasting address, once a device of the case has it there.
                        val said = (if (kind == Kind.EPUB) listOf(true, false) else listOf(true)).firstNotNullOf { moved ->
                            service.records[RecordRef(RecordKind.CHAPTER_STATE, SyncIds.chapterId(novelId, chapterUrl(c.toInt(), moved)))] as? SyncRecord.ChapterState
                        }
                        step["finished"]?.jsonObject?.get(c)?.let { expect("chapter $c finished in the account", it.jsonPrimitive.boolean, said.read) }
                        step["place"]?.jsonObject?.get(c)?.let { expect("the place in chapter $c in the account", it.jsonPrimitive.double, said.progress?.fraction) }
                    }
                    step["history"]?.jsonObject?.forEach { (name, list) ->
                        var lines = list.jsonArray.map { it.jsonPrimitive.int }
                        // Android leaves History as it is when it takes a place over a later opening here: no line is added.
                        if (this@ContinueSyncVectorsTest.name == "round-4") lines = lines - 10
                        expect("History on the $name", lines, devices.getValue(name).history())
                    }
                    step["held"]?.jsonObject?.forEach { (name, n) ->
                        expect("claims held on the $name", n.jsonPrimitive.int, devices.getValue(name).held())
                    }
                }
                else -> error("Unknown step $action")
            }
            if (action == "sync") device?.unshown = false
            if (device != null && kind == Kind.EPUB && !device.moved && action in setOf("sync", "fetch", "signIn", "restart")) {
                device.behind = device.behind || service.records.values.any { it is SyncRecord.ChapterState && hasLastingAddress(it.chapterUrl) || it is SyncRecord.Resume && isLasting(it) }
                if (device.behind && service.pushed.drop(before).any { it is SyncEdit.PutResume }) break
            }
            step["sendsResume"]?.takeIf { device?.behind != true }?.let {
                expect("a claim sent", it.jsonPrimitive.boolean, service.pushed.drop(before).any { edit -> edit is SyncEdit.PutResume })
            }
        }
        devices.values.forEach { it.install.database.close() }
        assertEquals("$name:\n" + wrong.joinToString("\n"), 0, wrong.size)
    }

    companion object {
        private const val SOURCE = 17L

        @JvmStatic
        @Parameterized.Parameters(name = "{0} {3}")
        fun vectors(): List<Array<Any>> = listOf("", "-extra", "-reread", "-first", "-outside").map { "continue-sync-vectors$it.json" }.flatMap { file ->
            val root = Json.parseToJsonElement(
                checkNotNull(ContinueSyncVectorsTest::class.java.getResource("/$file")) { "Missing $file" }.readText(),
            ).jsonObject
            val book = root.getValue("book").jsonObject
            root.getValue("vectors").jsonArray.flatMap {
                val vector = it.jsonObject
                val name = vector.getValue("name").jsonPrimitive.content
                val words = vector.getValue("steps").jsonArray.map { step -> step.jsonObject.getValue("do").jsonPrimitive.content }
                // An imported book's links are never shared, and no claim of one is held for them.
                val held = "share" in words || "hold" in words
                // Nor of an EPUB from a source, whose list also is the same on all devices that have the file.
                val listed = "list" in words || "chapters" in vector
                listOfNotNull(Kind.WEB, Kind.IMPORTED.takeUnless { held }, Kind.EPUB.takeUnless { held || listed })
                    .map { kind -> arrayOf(name, vector, book, kind) }
            }
        }
    }
}
