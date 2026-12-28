package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * A book takes another file while edits of its chapters wait. Those that belong to no push yet are taken back. A push
 * may have arrived already, so it stays as it was, and gets the answers it would have had without the file.
 */
class WithdrawnEditsTest {
    private val novel = SyncIds.novelId(7, "/book")
    private val other = SyncIds.novelId(7, "/other")
    private fun url(n: Int) = "/book/$n"
    private fun id(n: Int) = SyncIds.chapterId(novel, url(n))

    private enum class Kind { SINGLES, LIST, LIST_ONE_BY_ONE }

    /** How the push ends that is under way when the file changes. */
    private enum class End(val failure: SyncRemoteException? = null) {
        ACCEPTED,
        REFUSED,
        LOST(SyncRemoteException(RemoteFailure.UNAVAILABLE)),
        NOT_ARRIVED(SyncRemoteException(RemoteFailure.UNAVAILABLE)),
        THROTTLED(SyncRemoteException(RemoteFailure.UNAVAILABLE, retryAfterSeconds = 60, throttled = true)),
        OTHER_REQUEST(SyncRemoteException(RemoteFailure.TOKEN_MISMATCH)),
        UNREADABLE(SyncRemoteException(RemoteFailure.INVALID)),
        ONE_UNREADABLE(SyncRemoteException(RemoteFailure.INVALID, unreadable = listOf(0))),
    }

    private data class Sent(val token: String, val edits: List<StampedEdit>, val marks: ChapterMarks?)

    private inner class Phone(private val kind: Kind, private val end: End, during: suspend Phone.() -> Unit) {
        val store = SqliteSyncStore()
        val service = FakeSyncService { NOW }
        val pushes = ArrayList<Sent>()
        private var pending: (suspend Phone.() -> Unit)? = during
        private var waitForList = kind == Kind.LIST_ONE_BY_ONE
        private val remote = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
                push(deviceId, clientToken, edits, null, null, null)

            override suspend fun push(
                deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?, cursor: String?, chapterMarks: ChapterMarks?,
            ): PushResponse {
                val list = kind != Kind.SINGLES && (chapterMarks != null || edits.size > 2)
                if (waitForList && list) {
                    // The service does not read the list, so its chapters go as single edits.
                    waitForList = false
                    throw SyncRemoteException(RemoteFailure.INVALID)
                }
                val change = pending?.takeIf { list || kind == Kind.SINGLES }
                    ?: return service.remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks).also { pushes += Sent(clientToken, edits, chapterMarks) }
                pending = null
                pushes += Sent(clientToken, edits, chapterMarks)
                assertEquals(kind == Kind.LIST, chapterMarks != null)
                change()
                if (end == End.ACCEPTED || end == End.LOST) {
                    val answer = service.remote.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks)
                    if (end == End.ACCEPTED) return answer
                }
                end.failure?.let { throw it }
                return PushResponse(
                    edits.map { EditResult.Rejected(Rejection.OTHER) }, NOW, features = service.features,
                    chapterMarks = chapterMarks?.let {
                        ChapterMarksResult.Applied(ChapterMarksApplied(refused = listOf(RefusedMarks(Rejection.OTHER, chapters = it.chapters.indices.toList()))))
                    },
                )
            }
        }
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, remote, SyncClock.wallOnly { NOW }, Random(5))

        suspend fun start() {
            service.features = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true)
            engine.sync()
            engine.queue(SyncEdit.PutNovel(other, 7, "/other", Membership(true, 0), NovelSnapshot("Other")))
            engine.queue(SyncEdit.PutResume(novel, id(MOVED), chapterTitle = "Tale $MOVED"))
            if (kind == Kind.SINGLES) for (n in CHAPTERS) engine.queue(read(n))
            else engine.markChapters(novel, true, ReadCause.BULK, CHAPTERS.map { ChapterMark(url(it), "Tale $it", it.toDouble()) }, NOW)
        }

        fun chapters() = service.live().values.filterIsInstance<SyncRecord.ChapterState>().associateBy({ it.chapterUrl }) { listOf(it.read, it.chapterTitle, it.hlc) }
        fun resume() = (service.record(RecordRef(RecordKind.RESUME, novel)) as SyncRecord.Resume).run { chapterId to chapterTitle }
        fun other() = (service.record(RecordRef(RecordKind.NOVEL, other)) as SyncRecord.Novel).run { inLibrary to membershipRevision }
    }

    private fun read(n: Int, title: Int = n) =
        SyncEdit.PutChapterState(id(n), novel, url(n), ReadIntent(true, ReadCause.EXPLICIT), chapterTitle = "Tale $title")

    /** What an app does when chapter [MOVED] is at [NEW] in the new file. */
    private suspend fun Phone.takeFile() {
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(MOVED))) { _, title -> ChapterMark(url(NEW), title) } }
        engine.queue(read(NEW, MOVED))
        engine.queue(SyncEdit.PutResume(novel, id(NEW), chapterTitle = "Tale $MOVED"))
    }

    private suspend fun Phone.finish(what: String) {
        repeat(4) { runCatching { engine.sync() }.exceptionOrNull()?.let { assertTrue("$what: $it", it is SyncRemoteException) } }
        engine.retryRejected()
        engine.sync()
        assertTrue("$what: ${store.outbox}", store.outbox.isEmpty())
    }

    @Test fun aPushGetsTheAnswersItWouldHaveHadWithoutTheNewFile() = runBlocking {
        for (kind in Kind.entries) for (end in End.entries) {
            val what = "$kind $end"
            val same = Phone(kind, end) { }
            val changed = Phone(kind, end) { takeFile() }
            for (phone in listOf(same, changed)) { phone.start(); phone.finish(what) }
            // Everything of the push is there, the moved chapter at its old address with its title.
            assertEquals(what, same.chapters(), changed.chapters() - url(NEW))
            assertEquals(what, true to 1L, changed.other())
            assertEquals(what, same.other(), changed.other())
            // And what counts now came after it.
            assertEquals(what, listOf(true, "Tale $MOVED"), changed.chapters().getValue(url(NEW)).take(2))
            assertEquals(what, id(NEW) to "Tale $MOVED", changed.resume())
            assertEquals(what, id(MOVED) to "Tale $MOVED", same.resume())
        }
    }

    @Test fun aPushWithoutAnAnswerIsRepeatedAsItWas() = runBlocking {
        for (kind in Kind.entries) for (end in listOf(End.LOST, End.NOT_ARRIVED)) {
            val phone = Phone(kind, end) { takeFile() }
            phone.start()
            assertTrue(runCatching { phone.engine.sync() }.exceptionOrNull() is SyncRemoteException)
            val first = phone.pushes.last()
            // Another new file meanwhile changes nothing of that either.
            phone.store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(MOVED), url(NEW))) { _, _ -> null } }
            phone.engine.sync()
            assertEquals("$kind $end", first, phone.pushes[phone.pushes.indexOf(first) + 1])
            assertEquals("$kind $end", null, phone.chapters()[url(NEW)])
        }
    }

    /** Nothing was sent yet: only the new address is told, and of a chapter the file does not have nothing at all. */
    @Test fun whatBelongsToNoPushIsTakenBack() = runBlocking {
        for (kind in listOf(Kind.SINGLES, Kind.LIST)) for (listed in listOf(true, false)) {
            val what = "$kind $listed"
            val phone = Phone(kind, End.ACCEPTED) { }
            phone.start()
            phone.store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(MOVED))) { _, _ -> if (listed) ChapterMark(url(NEW), "Tale $NEW", NEW.toDouble()) else null } }
            if (listed) phone.engine.queue(read(NEW, MOVED))
            phone.finish(what)
            assertEquals(what, (CHAPTERS - MOVED + listOf(NEW).filter { listed }).map(::url).toSet(), phone.chapters().keys)
            // Where to resume has the title the chapter has in the new file.
            if (listed) assertEquals(what, id(NEW) to "Tale $NEW", phone.resume())
            else assertEquals(what, null, phone.service.record(RecordRef(RecordKind.RESUME, novel)))
            assertEquals(what, true to 1L, phone.other())
        }
    }

    private fun marks(range: IntRange) = range.map { ChapterMark(url(it), "Tale $it", it.toDouble()) }

    /**
     * One row holds the list, and only its first 40 marks were in the lost push. The row stays whole, so a chapter
     * further on is told too, although the file does not have it any more. No other chapter shows its mark.
     */
    @Test fun aListOfWhichAPartWentOutStaysWhole() = runBlocking {
        val service = FakeSyncService { NOW }
        service.features = SyncFeatures(chapterMarks = true)
        val store = SqliteSyncStore()
        fun restart() = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, service.remote,
            SyncClock.wallOnly { NOW }, Random(91L + service.pushes.size))
        val engine = restart()
        engine.sync()
        engine.markChapters(novel, true, ReadCause.BULK, marks(1..64), NOW).single()
        service.features = SyncFeatures(chapterMarks = false)
        engine.fetch()
        service.loseNextPushAnswer = true
        assertTrue(runCatching { engine.sync() }.exceptionOrNull() is SyncRemoteException)
        val first = service.pushes.last()
        val row = store.outbox.values.single()
        assertEquals(first.token, row.batch)
        assertEquals(40, row.batchSize)
        assertEquals((1..40).map(::url), first.edits.map { (it.edit as SyncEdit.PutChapterState).chapterUrl })

        // Chapter 1 went out already, 63 did not.
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(1), url(63))) { _, _ -> null } }
        val resumed = restart()
        repeat(2) { resumed.sync() }
        assertEquals(listOf(first.edits, first.edits), service.pushes.filter { it.token == first.token }.map { it.edits })
        assertTrue(store.outbox.isEmpty())
        val marked = service.live().values.filterIsInstance<SyncRecord.ChapterState>()
        assertTrue(url(1) in marked.map { it.chapterUrl })
        for (mark in marked) assertEquals(mark.chapterUrl, url(mark.chapterTitle!!.removePrefix("Tale ").toInt()))
    }

    /** Retry must retain an unrelated refusal, but never revive the unlisted chapter or its opening. */
    @Test fun refusedMarksAndAnUnsentResumeFollowTwoChangesBeforeTheRetry() = runBlocking {
        val service = FakeSyncService { NOW }
        service.features = SyncFeatures(chapterMarks = true)
        val store = SqliteSyncStore()
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, service.remote,
            SyncClock.wallOnly { NOW }, Random(92))
        engine.sync()
        engine.markChapters(novel, true, ReadCause.BULK, marks(1..12), NOW)
        service.refuseChapterMarks = { _, mark ->
            if (mark.chapterUrl in setOf(url(2), url(3))) Rejection.QUOTA_EXCEEDED to "chapter_states" else null
        }
        assertEquals(2, engine.sync().rejected)
        val left = store.outbox.values.single { (it.edit as SyncEdit.PutChapterState).chapterUrl == url(3) }
        assertEquals(Rejection.QUOTA_EXCEEDED, left.rejection)
        engine.queue(SyncEdit.PutResume(novel, id(2), chapterTitle = "Tale 2"))
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(2))) { _, _ -> ChapterMark(url(20), "Tale 20") } }
        val moved = store.outbox.values.single { it.edit is SyncEdit.PutResume }
        assertEquals(id(20) to "Tale 20", (moved.edit as SyncEdit.PutResume).run { chapterId to chapterTitle })
        engine.queue(read(20, 2))
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(20))) { _, _ -> null } }
        engine.sync()
        assertEquals(listOf(left), store.outbox.values.toList())
        service.refuseChapterMarks = { _, _ -> null }
        assertEquals(1, engine.retryRejected())
        engine.sync()
        assertTrue(store.outbox.isEmpty())
        assertEquals(null, service.record(RecordRef(RecordKind.RESUME, novel)))
        val sent = service.live().values.filterIsInstance<SyncRecord.ChapterState>().map { it.chapterUrl }.toSet()
        assertEquals(((1..12) - 2).map(::url).toSet(), sent)
    }

    /** Removing a few chapters can leave fewer than the normal ten for a list. Keep each request on its own chapter. */
    @Test fun trimmingAnUnsentListTwiceKeepsTheRightRequestMask() = runBlocking {
        val service = FakeSyncService { NOW }
        service.features = SyncFeatures(chapterMarks = true)
        val store = SqliteSyncStore()
        val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1"), store, service.remote,
            SyncClock.wallOnly { NOW }, Random(93))
        engine.sync()
        val original = store.transaction {
            queueChapterMarks(novel, true, ReadCause.BULK, marks(1..12), wallNow = NOW,
                requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = setOf(url(1), url(4), url(7))).single()
        }
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(1), url(12))) { _, _ -> null } }
        store.database.transaction { SyncRecords(it).withdraw(novel, setOf(url(3))) { _, _ -> null } }
        val waiting = store.outbox.values.single()
        val kept = (waiting.edit as SyncEdit.PutChapterMarks).chapters
        assertEquals(original.hlc, waiting.hlc)
        assertEquals(original.requestEpoch, waiting.requestEpoch)
        assertEquals(setOf(1, 4), decodeUnchangedMask(waiting.unchangedIndices, kept.size))
        val expected = ((1..12) - setOf(1, 3, 12)).map(::url)
        assertEquals(expected, kept.map { it.chapterUrl })
        engine.sync()
        assertTrue(store.outbox.isEmpty())
        val sent = service.live().values.filterIsInstance<SyncRecord.ChapterState>().map { it.chapterUrl }.toSet()
        assertEquals(expected.toSet(), sent)
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val MOVED = 1
        const val NEW = 40
        val CHAPTERS = (1..30).toList()
    }
}
