package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/**
 * Tests every app promise of the whole-list (`chapterMarks`), push `cursor`, `blocks` pull,
 * and `SyncFeatures` contract. [SqlChapterMarksEngineTest] runs the same suite over SQLite.
 */
open class ChapterMarksEngineTest {
    protected open fun newStore(): SyncStore = MemorySyncStore()

    private var now = 1_700_000_000_000L
    private val service = FakeSyncService { now }
    private val novelId = SyncIds.novelId(7, "/n/1")
    private val novelRef = RecordRef(RecordKind.NOVEL, novelId)

    private fun chapterId(n: Int) = SyncIds.chapterId(novelId, "/c/$n")
    private fun chapterRef(n: Int) = RecordRef(RecordKind.CHAPTER_STATE, chapterId(n))
    private fun mark(n: Int, title: String? = "Chapter $n", number: Double? = n.toDouble()) =
        ChapterMark("/c/$n", title, number)

    private fun marks(count: Int, start: Int = 1) = List(count) { mark(start + it) }

    private fun novelEdit(n: Int = 1, inLibrary: Boolean = true) =
        SyncEdit.PutNovel(SyncIds.novelId(7, "/n/$n"), 7, "/n/$n", Membership(inLibrary, 0), NovelSnapshot("Novel $n"))

    private inner class Device(seed: Long, val store: SyncStore = newStore()) {
        var skew = 0L
        var engine = newEngine(seed)

        fun newEngine(seed: Long) = SyncEngine(
            "owner", SyncDevice(SyncDevice.Platform.ANDROID, "0.9.0", "Phone"), store,
            service.remote, { now + skew }, Random(seed),
        )

        /** Simulates an app restart: fresh in-memory SyncEngine on the same persisted store. */
        fun restart(seed: Long = 99) {
            engine = newEngine(seed)
        }

        suspend fun sync() = engine.sync()
        suspend fun fetch() = engine.fetch()
        suspend fun state(): SyncState? = store.transaction { state() }
        suspend fun outbox(): List<QueuedEdit> = store.transaction { queued(0, 10_000) }
        suspend fun record(ref: RecordRef): SyncRecord? = store.transaction { stored(ref)?.record }
    }

    // ---- Section 1: SyncFeatures ----

    @Test fun featuresSavedFromPullAndPushClearedOnSignOutAndWithoutThemWorksAsBefore() = runBlocking {
        val a = Device(1)
        // Without features (default all false): behaves exactly as 0.8.0.
        a.engine.sync()
        assertEquals(SyncFeatures(), a.state()?.features)
        assertEquals(listOf(false), service.pullBlocksRequested)

        val queued = a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(25), firstReadAt = now - 1_000)
        assertEquals(25, queued.size)
        assertTrue(queued.all { it.edit is SyncEdit.PutChapterState })
        a.sync()
        assertNull(service.pushes.last().cursor)
        assertNull(service.pushes.last().chapterMarks)
        assertEquals(25, service.pushes.last().edits.size)

        // Features appear on pull -> persisted in sync_state.
        service.features = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true, actions = true)
        a.sync()
        assertEquals(service.features, a.state()?.features)

        // Features survive restart and disappear when cleared on sign-out.
        a.restart()
        assertEquals(service.features, a.state()?.features)
        a.store.clear()
        assertNull(a.state())

        // Features also updated from a push answer when they turn off mid-session.
        val b = Device(2)
        b.sync()
        assertTrue(b.state()!!.features.chapterMarks)
        service.features = SyncFeatures(chapterMarks = false, pushCursor = false, blocks = false)
        b.engine.queue(novelEdit())
        b.sync()
        assertEquals(SyncFeatures(), b.state()!!.features)
    }

    // ---- Section 2: Whole-list chapterMarks ----

    @Test fun markChaptersThresholdSplittingDeduplicationAndReadFalse() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()

        // Fewer than 10 chapters -> single edits.
        val nine = a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(9))
        assertEquals(9, nine.size)
        assertTrue(nine.all { it.edit is SyncEdit.PutChapterState })
        a.sync()
        assertEquals(1, service.pushes.size)
        assertNull(service.pushes.single().chapterMarks)
        assertEquals(9, service.pushes.single().edits.size)

        // 2,000 chapters -> 1 PutChapterMarks -> 1 push!
        val twoThousand = a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(2_000), firstReadAt = now - 5_000)
        assertEquals(1, twoThousand.size)
        val listEdit = twoThousand.single().edit as SyncEdit.PutChapterMarks
        assertEquals(2_000, listEdit.chapters.size)
        val pushesBefore = service.pushes.size
        a.sync()
        assertEquals(pushesBefore + 1, service.pushes.size)
        val sent = service.pushes.last()
        assertTrue(sent.edits.isEmpty())
        assertNull(sent.lock)
        assertEquals(2_000, sent.chapterMarks?.chapters?.size)
        assertEquals(true, (a.record(chapterRef(2_000)) as SyncRecord.ChapterState).read)

        // 2,005 chapters -> 1 list of 2,000 + 5 single edits.
        val splitTrail = a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(2_005), firstReadAt = now - 5_000)
        assertEquals(6, splitTrail.size)
        assertTrue(splitTrail[0].edit is SyncEdit.PutChapterMarks)
        assertEquals(2_000, (splitTrail[0].edit as SyncEdit.PutChapterMarks).chapters.size)
        // read: false drops firstReadAt.
        assertNull((splitTrail[0].edit as SyncEdit.PutChapterMarks).firstReadAt)
        assertTrue(splitTrail.drop(1).all { it.edit is SyncEdit.PutChapterState && it.edit.firstReadAt == null })

        // 2,010 chapters -> 2 lists (2,000 + 10).
        a.sync()
        val twoLists = a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(2_010))
        assertEquals(2, twoLists.size)
        assertEquals(2_000, (twoLists[0].edit as SyncEdit.PutChapterMarks).chapters.size)
        assertEquals(10, (twoLists[1].edit as SyncEdit.PutChapterMarks).chapters.size)
        a.sync()

        // Deduplication preserves first-seen order and keeps latest label; invalid URLs dropped.
        val dupInput = listOf(ChapterMark("", "bad", 0.0)) +
            List(10) { ChapterMark("/c/${it + 1}", "Old ${it + 1}", it + 1.0) } +
            listOf(ChapterMark("/c/1", "Updated 1", 1.5))
        val deduped = a.engine.markChapters(novelId, read = true, ReadCause.BULK, dupInput)
        assertEquals(1, deduped.size)
        val dedupChapters = (deduped.single().edit as SyncEdit.PutChapterMarks).chapters
        assertEquals(10, dedupChapters.size)
        assertEquals("/c/1", dedupChapters[0].chapterUrl)
        assertEquals("Updated 1", dedupChapters[0].chapterTitle)
        assertEquals(1.5, dedupChapters[0].chapterNumber)
    }

    @Test fun largeUtf8BodySplitsBelow900Kb() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()
        // Each chapter has a 400-char 3-byte UTF-8 title (~1,200 bytes) -> 1,000 chapters > 1.2 MB > 900 KB!
        val bigTitle = "漢".repeat(400)
        val heavy = List(1_000) { ChapterMark("/c/${it + 1}", bigTitle, (it + 1).toDouble()) }
        val queued = a.engine.markChapters(novelId, read = true, ReadCause.BULK, heavy)
        assertTrue("Expected split into multiple lists, got ${queued.size}", queued.size >= 2)
        for (entry in queued) {
            val edit = entry.edit as SyncEdit.PutChapterMarks
            val body = pushJson(
                "dev_" + "a".repeat(26), "tok", emptyList(), null, null,
                ChapterMarks(edit.novelId, edit.read, edit.cause, entry.hlc, edit.firstReadAt, edit.chapters),
            ).toString()
            val bytes = body.toByteArray(Charsets.UTF_8).size
            assertTrue("Push body $bytes exceeded 900 KB", bytes <= ChapterMarks.MAX_BODY_BYTES)
        }
    }

    @Test fun readFalseCreatesRecordsForUnreadChaptersSoOlderOfflineReadLoses() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        val b = Device(2)
        a.sync()
        b.sync()

        // Device B reads chapter 5 offline at t = now.
        b.engine.queue(SyncEdit.PutChapterState(chapterId(5), novelId, "/c/5", ReadIntent(true, ReadCause.EXPLICIT), now))

        // Later, Device A marks 1..15 unread (even though A thinks none were read).
        now += 10_000
        a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(15))
        a.sync()
        // Device A reconstructed and stored a record with read=false even for never-read chapters.
        val ch5OnA = a.record(chapterRef(5)) as SyncRecord.ChapterState
        assertFalse(ch5OnA.read)

        // Device B comes online and syncs its older offline read -> loses to A's newer read: false!
        b.sync()
        assertFalse((b.record(chapterRef(5)) as SyncRecord.ChapterState).read)
        assertFalse((service.record(chapterRef(5)) as SyncRecord.ChapterState).read)
    }

    @Test fun orderWithSingleEditsAndRestartWithLostAnswer() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()

        // Single edit before, list in middle, single edit after.
        a.engine.queue(novelEdit())
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(12))
        a.engine.queue(SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", ReadIntent(false, ReadCause.EXPLICIT)))

        val outbox = a.outbox()
        assertEquals(3, outbox.size)
        assertTrue(outbox[0].edit is SyncEdit.PutNovel)
        assertTrue(outbox[1].edit is SyncEdit.PutChapterMarks)
        assertTrue(outbox[2].edit is SyncEdit.PutChapterState)
        assertTrue(outbox[0].hlc < outbox[1].hlc && outbox[1].hlc < outbox[2].hlc)

        // Lose the answer to the list push (push #2).
        service.beforePush = { if (service.pushes.size == 1) service.loseNextPushAnswer = true }
        try {
            a.sync()
            fail("Expected lost answer")
        } catch (expected: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, expected.failure)
        }
        service.beforePush = null

        // Restart the app while the list push is unanswered.
        a.restart()
        assertNull("fetch() must return null while a list push is unanswered", a.fetch())
        val remaining = a.outbox()
        assertEquals(2, remaining.size)
        val inFlightToken = remaining[0].batch
        assertNotNull(inFlightToken)

        a.sync()
        // Same token repeated for the list, then single edit unread chapter 1!
        val listPushes = service.pushes.filter { it.chapterMarks != null }
        assertEquals(2, listPushes.size)
        assertEquals(listPushes[0].token, listPushes[1].token)
        assertEquals(listPushes[0].chapterMarks, listPushes[1].chapterMarks)
        assertTrue(a.outbox().isEmpty())
        assertFalse((a.record(chapterRef(1)) as SyncRecord.ChapterState).read)
        assertTrue((a.record(chapterRef(2)) as SyncRecord.ChapterState).read)
    }

    @Test fun listIsDequeuedOnlyWhenAnswerHasChapterMarks() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(10))

        // Case A: service still advertises chapterMarks=true, yet omits chapterMarks from answer -> must NOT dequeue!
        service.ignoreChapterMarks = true
        try {
            a.sync()
            fail("Expected UNAVAILABLE when chapterMarks omitted while feature still true")
        } catch (expected: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, expected.failure)
        }
        assertEquals(1, a.outbox().size)
        assertTrue(a.outbox().single().edit is SyncEdit.PutChapterMarks)

        // Case B: service rolls back (features.chapterMarks=false, omits chapterMarks) -> NOT dequeued, falls back to singles!
        service.features = SyncFeatures(chapterMarks = false)
        a.sync()
        assertTrue(a.outbox().isEmpty())
        assertFalse(a.state()!!.features.chapterMarks)
        for (i in 1..10) assertTrue((a.record(chapterRef(i)) as SyncRecord.ChapterState).read)
    }

    @Test fun settleAllFourCasesRecordsAbsentRefusedReconstructedAndPullNeeded() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        val b = Device(2)
        a.sync()
        b.sync()

        // Chapter 1: B already read it with earlier firstReadAt and progress 0.6.
        val earlierFirst = now - 50_000
        b.engine.queue(
            SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", ReadIntent(true, ReadCause.EXPLICIT), earlierFirst, ChapterProgress(0.6)),
        )
        b.sync()
        a.sync()

        // A marks 1..12 read offline at t = now.
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(12), firstReadAt = now - 10_000)

        // Later, B marks chapter 2 unread with a NEWER stamp and syncs first (so A's read on chapter 2 loses!).
        now += 20_000
        b.engine.queue(SyncEdit.PutChapterState(chapterId(2), novelId, "/c/2", ReadIntent(false, ReadCause.EXPLICIT), chapterTitle = "Newer B", chapterNumber = 2.5))
        b.sync()

        // Chapter 3 is absent (restored/deleted after stamp); chapter 4 & 5 refused (quota + too large); 6..12 reconstructed.
        service.absentChapterMarks = { pos, _ -> pos == 2 } // 0-indexed pos 2 = /c/3
        service.refuseChapterMarks = { pos, _ ->
            when (pos) {
                3 -> Rejection.QUOTA_EXCEEDED to "chapter_states" // /c/4
                4 -> Rejection.RECORD_TOO_LARGE to null // /c/5
                else -> null
            }
        }
        val report = a.sync()
        assertEquals(2, report.rejected)

        // Case 1 (records): chapter 2 kept B's newer read=false and label.
        val ch2 = a.record(chapterRef(2)) as SyncRecord.ChapterState
        assertFalse(ch2.read)
        assertEquals("Newer B", ch2.chapterTitle)
        assertEquals(2.5, ch2.chapterNumber)
        // Case 1/4: chapter 1 kept earlier firstReadAt and progress 0.6.
        val ch1 = a.record(chapterRef(1)) as SyncRecord.ChapterState
        assertTrue(ch1.read)
        assertEquals(earlierFirst, ch1.firstReadAt)
        assertEquals(ChapterProgress(0.6), ch1.progress)
        // Case 2 (absent): chapter 3 not stored.
        assertNull(a.record(chapterRef(3)))
        // Case 3 (refused): chapters 4 & 5 set aside as single edits with reason & quotaCode!
        val parked = a.outbox()
        assertEquals(2, parked.size)
        assertEquals(Rejection.QUOTA_EXCEEDED, parked[0].rejection)
        assertEquals("chapter_states", parked[0].rejectionQuotaCode)
        assertEquals("/c/4", (parked[0].edit as SyncEdit.PutChapterState).chapterUrl)
        assertEquals(Rejection.RECORD_TOO_LARGE, parked[1].rejection)
        assertEquals("/c/5", (parked[1].edit as SyncEdit.PutChapterState).chapterUrl)
        // Case 4 (reconstructed): chapters 6..12 stored with read=true, sent labels, seq=seqs.last.
        val ch6 = a.record(chapterRef(6)) as SyncRecord.ChapterState
        assertTrue(ch6.read)
        assertEquals("Chapter 6", ch6.chapterTitle)
        assertEquals(6.0, ch6.chapterNumber)

        // Retrying refused single edits succeeds once refusal lifts.
        service.refuseChapterMarks = { _, _ -> null }
        service.absentChapterMarks = { _, _ -> false }
        assertEquals(2, a.engine.retryRejected())
        a.sync()
        assertTrue(a.outbox().isEmpty())
        assertTrue((a.record(chapterRef(4)) as SyncRecord.ChapterState).read)
        assertTrue((a.record(chapterRef(5)) as SyncRecord.ChapterState).read)

        // pullNeeded: list dequeued, stored records untouched until pull runs, no cursor skip.
        service.features = SyncFeatures(chapterMarks = true, pushCursor = true)
        a.sync()
        a.skew = 0
        now += 30_000
        service.forcePullNeeded = true
        val pullsBefore = service.pulls
        a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(12))
        a.sync()
        assertTrue("Pull must run after pullNeeded", service.pulls > pullsBefore)
        assertTrue(a.outbox().isEmpty())
        for (i in 1..12) assertFalse((a.record(chapterRef(i)) as SyncRecord.ChapterState).read)
        service.forcePullNeeded = false
    }

    @Test fun storeOnlyIfNewerThanWhatYouHoldOnRepeatedPush() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        val b = Device(2)
        a.sync()
        b.sync()

        // Device A pushes a list of 10 chapters, but answer is lost after service applies it.
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(10))
        service.loseNextPushAnswer = true
        try {
            a.sync()
            fail("Expected lost answer")
        } catch (_: SyncRemoteException) {
        }
        val firstPushSeq = (service.record(chapterRef(1)) as SyncRecord.ChapterState).seq

        // Device B writes a newer state (read = false) for chapter 1 and pushes.
        now += 10_000
        b.engine.queue(SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", ReadIntent(false, ReadCause.EXPLICIT)))
        b.sync()
        val newerSeq = (service.record(chapterRef(1)) as SyncRecord.ChapterState).seq
        assertTrue(newerSeq > firstPushSeq)

        // Simulate A having already stored chapter 1 at newerSeq and cursor past firstPushSeq (with chapter 2 deleted).
        a.store.transaction {
            put(service.record(chapterRef(1))!!, 1)
            val s = checkNotNull(state())
            saveState(s.copy(cursor = "c1.1.$newerSeq"))
        }

        // Now A retries its unanswered list push: receives the OLD first answer (seq = firstPushSeq < newerSeq).
        // Chapter 1 must keep newerSeq (read=false); chapter 2 (not stored, seq <= cursorSeq) must stay deleted!
        a.sync()
        val ch1 = a.record(chapterRef(1)) as SyncRecord.ChapterState
        assertEquals(newerSeq, ch1.seq)
        assertFalse(ch1.read)
        assertNull("Stale replay must not resurrect chapter 2 behind cursor", a.record(chapterRef(2)))
    }

    @Test fun clockAheadRestampsListAndEditsBehindItAndInvalidFirstReadParks() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()

        // Clock 1 hour ahead -> clock_ahead on list push -> re-stamps list (clamping firstReadAt) and edit behind it!
        a.skew = 3_600_000L
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(10), firstReadAt = now + 3_600_000L)
        a.engine.queue(novelEdit())
        a.sync()
        assertTrue(a.outbox().isEmpty())
        val ch1 = a.record(chapterRef(1)) as SyncRecord.ChapterState
        assertTrue(ch1.hlc.wallMillis <= now + Hlc.MAX_AHEAD_MILLIS)
        assertTrue(checkNotNull(ch1.firstReadAt) <= ch1.hlc.wallMillis)
        assertNotNull(a.record(novelRef))

        // invalid_first_read parks immediately (force bad firstReadAt via direct queue).
        a.skew = 0
        a.engine.queue(SyncEdit.PutChapterMarks(novelId, true, ReadCause.BULK, EARLIEST_FIRST_READ - 1, marks(10)))
        val report = a.sync()
        assertEquals(1, report.rejected)
        assertEquals(Rejection.INVALID_FIRST_READ, a.outbox().single().rejection)
    }

    @Test fun fallbackToSingleEditsOnValidationErrorAndFeatureDisappearingKeepsOrderAndStamp() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()

        // Queue list of 50 chapters (read = true), followed by a single edit marking chapter 1 UNREAD.
        val listQueued = a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(50)).single()
        val listStamp = listQueued.hlc
        a.engine.queue(SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", ReadIntent(false, ReadCause.EXPLICIT)))

        // Service rejects the PutChapterMarks with ValidationException -> falls back to single edits in-place!
        service.unreadable = { it is SyncEdit.PutChapterMarks }
        a.sync()
        service.unreadable = { false }

        assertTrue(a.outbox().isEmpty())
        // Single edits from the list MUST carry the list's exact stamp and have gone BEFORE the later unread edit!
        val singlePushes = service.pushes.filter { it.edits.isNotEmpty() }
        // 50 chapters -> 40 + 10 = 2 fallback pushes, then 1 push for the trailing single edit!
        assertEquals(3, singlePushes.size)
        assertEquals(40, singlePushes[0].edits.size)
        assertTrue(singlePushes[0].edits.all { it.hlc == listStamp })
        assertEquals(10, singlePushes[1].edits.size)
        assertTrue(singlePushes[1].edits.all { it.hlc == listStamp })
        assertEquals(1, singlePushes[2].edits.size)
        assertFalse((a.record(chapterRef(1)) as SyncRecord.ChapterState).read)
        assertTrue((a.record(chapterRef(2)) as SyncRecord.ChapterState).read)

        // Fallback mid-drain survives restart (repeating same slice & token) and handles named unreadable chapter!
        val secondList = a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(50)).single()
        service.features = SyncFeatures(chapterMarks = false) // Feature switched off before sending!
        // Lose answer on first fallback slice (40 chapters), then restart.
        val targetPushCount = service.pushes.size
        service.beforePush = { if (service.pushes.size == targetPushCount) service.loseNextPushAnswer = true }
        try {
            a.sync()
            fail("Expected lost fallback slice answer")
        } catch (_: SyncRemoteException) {
        }
        service.beforePush = null
        a.restart()
        val midOutbox = a.outbox().single()
        assertEquals(secondList.position, midOutbox.position)
        assertNotNull(midOutbox.batch)
        assertEquals(40, midOutbox.batchSize)

        // Make chapter 45 unreadable (named) during second slice!
        service.unreadable = { it is SyncEdit.PutChapterState && it.chapterUrl == "/c/45" }
        service.nameTheUnreadable()
        val fallbackReport = a.sync()
        service.unreadable = { false }
        assertEquals(1, fallbackReport.rejected)
        val parked = a.outbox().single()
        assertEquals(Rejection.INVALID, parked.rejection)
        assertEquals("/c/45", (parked.edit as SyncEdit.PutChapterState).chapterUrl)
        assertFalse((a.record(chapterRef(44)) as SyncRecord.ChapterState).read)
        assertFalse((a.record(chapterRef(46)) as SyncRecord.ChapterState).read)
    }

    @Test fun throttledWholeListLetsWaitingReadingPlaceGoAhead() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()

        // 2,000-chapter list costs 50 changes; reading place costs 1 change. Allowance = 1!
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(2_000))
        a.engine.queue(SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", progress = ChapterProgress(0.4)))
        service.allowance = 1

        try {
            a.sync()
            fail("Expected throttled exception")
        } catch (expected: SyncRemoteException) {
            assertTrue(expected.throttled)
        }
        // The reading place went through while the 2,000-chapter list stays queued!
        assertEquals(ChapterProgress(0.4), (service.record(chapterRef(1)) as SyncRecord.ChapterState).progress)
        assertEquals(1, a.outbox().size)
        assertTrue(a.outbox().single().edit is SyncEdit.PutChapterMarks)
    }

    // ---- Section 3: Push cursor ----

    @Test fun pushCursorSkipsPostPushPullKeepsLookPullAndNeverMovesBack() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true, pushCursor = true)
        val a = Device(1)
        val b = Device(2)

        // Before first upToDate pull in this run: no cursor sent.
        a.engine.queue(novelEdit(1))
        a.sync()
        assertNull(service.pushes.single().cursor)
        assertEquals(1, service.pulls) // Post-push pull ran.

        // Now pulledUpToDate == true: push sends cursor, gets cursor back, skips post-push pull!
        val pullsBefore = service.pulls
        a.engine.queue(novelEdit(2))
        a.sync()
        assertNotNull(service.pushes.last().cursor)
        assertEquals("Post-push pull should be skipped", pullsBefore, service.pulls)
        assertEquals("c1.1.${service.headSeq}", a.state()?.cursor)

        // Multi-push sync: returned cursor from push 1 is sent on push 2, skipping post-push pull!
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(10))
        a.engine.queue(novelEdit(3))
        a.sync()
        assertEquals(pullsBefore, service.pulls)
        val p1 = service.pushes[service.pushes.size - 2]
        val p2 = service.pushes.last()
        assertNotNull(p1.cursor)
        assertNotNull(p2.cursor)
        assertNotEquals(p1.cursor, p2.cursor)

        // Waiting reading place: keeps pull BEFORE push (look()), skips pull AFTER push!
        val pullsBeforePlace = service.pulls
        a.engine.queue(SyncEdit.PutResume(novelId, chapterId(1)))
        a.sync()
        assertEquals("look() pull must still run before waiting place", pullsBeforePlace + 1, service.pulls)

        // Another device writes -> service withholds cursor -> post-push pull runs!
        b.sync()
        b.engine.queue(novelEdit(4))
        b.sync()
        val pullsBeforeConflict = service.pulls
        a.engine.queue(novelEdit(5))
        a.sync()
        assertEquals("Pull must run when another device wrote", pullsBeforeConflict + 1, service.pulls)
        assertNotNull(a.record(RecordRef(RecordKind.NOVEL, SyncIds.novelId(7, "/n/4"))))

        // After restart (pulledUpToDate == false): does NOT send cursor until a pull ends upToDate!
        a.restart()
        val pullsBeforeRestart = service.pulls
        a.engine.queue(novelEdit(6))
        a.sync()
        assertNull("Must not send cursor before upToDate pull in this run", service.pushes.last().cursor)
        assertEquals(pullsBeforeRestart + 1, service.pulls)

        // Hidden-lock push withholds cursor -> pull runs.
        val pullsBeforeLock = service.pulls
        a.store.transaction { queueHiddenLock(HiddenLock.DISABLED, SyncClock.wallOnly { now }) }
        a.sync()
        assertEquals(pullsBeforeLock + 1, service.pulls)

        // Repeated push (lost answer) -> pulls even if receipt had a cursor, and NEVER moves cursor backwards!
        val pullsBeforeRepeat = service.pulls
        a.engine.queue(novelEdit(7))
        service.loseNextPushAnswer = true
        try {
            a.sync()
            fail("Expected lost answer")
        } catch (_: SyncRemoteException) {
        }
        // Advance A's stored cursor ahead of the receipt's seq via another device + manual cursor state.
        b.engine.queue(novelEdit(8))
        b.sync()
        val higherCursor = "c1.1.${service.headSeq}"
        a.store.transaction { saveState(checkNotNull(state()).copy(cursor = higherCursor)) }
        a.sync()
        assertTrue("Pull must run after repeated push", service.pulls > pullsBeforeRepeat)
        assertTrue(cursorSeq(a.state()?.cursor)!! >= service.headSeq)

        // Unusable / expired cursor on push does not fail the push; pull runs and recovers.
        a.store.transaction { saveState(checkNotNull(state()).copy(cursor = "c1.999.0")) }
        a.engine.queue(novelEdit(9))
        a.sync()
        assertNotNull(a.record(RecordRef(RecordKind.NOVEL, SyncIds.novelId(7, "/n/9"))))
        assertEquals(1L, cursorEpoch(a.state()?.cursor))
    }

    // ---- Section 4: Pull blocks ----

    @Test fun pullBlocksUnpacksRowsOverridesDeletionsAndStoresLargePageInChunks() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true, pushCursor = true, blocks = true)
        val a = Device(1)
        a.sync()
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(2_000), firstReadAt = now - 5_000)
        a.sync()

        // Device B pulls all 2,000 chapters via blocks=true!
        var txCount = 0
        val countingStore = object : SyncStore {
            val inner = newStore()
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                txCount++
                return inner.transaction(block)
            }
            override suspend fun clear() = inner.clear()
        }
        val b = Device(2, countingStore)
        // First pull learns features.blocks=true (sent blocks=false), let's pre-seed features.blocks=true to verify 1-page block pull!
        b.store.transaction { saveState(SyncState("owner", "dev_" + "b".repeat(26), features = SyncFeatures(blocks = true))) }
        txCount = 0
        val pullsBefore = service.pulls
        val report = b.sync()
        assertEquals(pullsBefore + 1, service.pulls)
        assertTrue("Expected blocks=true on pull", service.pullBlocksRequested.last())
        assertEquals(2_000, report.pulled)
        // 2,000 records / PULL_CHUNK_SIZE (200) = 10 chunk transactions (plus open/sendable checks).
        assertTrue("Expected chunked transactions for 2,000-chapter block, got $txCount", txCount >= 10)
        assertEquals(true, (b.record(chapterRef(1)) as SyncRecord.ChapterState).read)
        assertEquals(true, (b.record(chapterRef(2_000)) as SyncRecord.ChapterState).read)

        // Interrupted mid-page AFTER chunk 0 (200 rows) commits leaves cursor unchanged,
        // so reopening the store with a new engine completes cleanly and keeps all rows + tombstones!
        val cInner = newStore()
        var committedChunks = 0
        var threw = false
        val flakyStore = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                if (!threw && committedChunks == 1) {
                    threw = true
                    throw IllegalStateException("Interrupted after chunk 0")
                }
                var wroteChapters = 0
                val result = cInner.transaction {
                    val wrapped = object : SyncTransaction by this {
                        override suspend fun put(record: SyncRecord, generation: Long) {
                            if (record is SyncRecord.ChapterState) wroteChapters++
                            this@transaction.put(record, generation)
                        }
                    }
                    wrapped.block()
                }
                if (wroteChapters >= 200) committedChunks++
                return result
            }
            override suspend fun clear() = cInner.clear()
        }
        val c = Device(3, flakyStore)
        cInner.transaction { saveState(SyncState("owner", "dev_" + "c".repeat(26), features = SyncFeatures(blocks = true))) }
        try {
            c.sync()
            fail("Expected simulated interruption after chunk 0")
        } catch (expected: IllegalStateException) {
            assertEquals("Interrupted after chunk 0", expected.message)
        }
        // Chunk 0 (200 rows) IS persisted, cursor MUST still be null, and scanDirty MUST be true!
        assertEquals(1, committedChunks)
        assertEquals(true, (cInner.transaction { stored(chapterRef(1))?.record } as? SyncRecord.ChapterState)?.read)
        assertEquals(true, (cInner.transaction { stored(chapterRef(200))?.record } as? SyncRecord.ChapterState)?.read)
        assertNull(cInner.transaction { stored(chapterRef(201)) })
        assertNull("Cursor must NOT be saved on intermediate chunks", cInner.transaction { state()?.cursor })
        assertTrue("scanDirty must be set after committed partial chunk", cInner.transaction { state()?.scanDirty } == true)

        // Reopen the store with a fresh engine and finish cleanly!
        val cReopened = Device(3, cInner)
        cReopened.sync()
        assertNotNull(cInner.transaction { state()?.cursor })
        assertFalse(cInner.transaction { state()?.scanDirty } == true)
        assertEquals(true, (cReopened.record(chapterRef(2_000)) as SyncRecord.ChapterState).read)

        // Custom block with per-row overrides, noFirstRead, removed tombstone, and AccountExport!
        val d = Device(4)
        d.sync()
        val baseHlc = Hlc(now + 1_000, 1, "dev_" + "x".repeat(26))
        val overrideHlc = Hlc(now + 2_000, 2, "dev_" + "y".repeat(26))
        val ch1 = chapterId(1)
        val ch2 = chapterId(2)
        val ch3 = chapterId(3)
        service.customPullBlocks = {
            emptyList<SyncRecord>() to listOf(
                ChapterBlock(
                    novelId = novelId,
                    seq = service.headSeq + 1,
                    read = true,
                    hlc = baseHlc,
                    firstReadAt = now - 20_000,
                    chapters = listOf(
                        ChapterBlockRow(chapterUrl = "/c/1", read = false, noFirstRead = true, hlc = overrideHlc, progress = ChapterProgress(0.75)),
                        ChapterBlockRow(chapterUrl = "/c/2", firstReadAt = now - 99_000, chapterTitle = "Custom", chapterNumber = 2.0),
                        ChapterBlockRow(chapterId = ch3, removed = true),
                    ),
                ),
            )
        }
        service.bumpSeq()
        d.sync()
        val d1 = d.record(chapterRef(1)) as SyncRecord.ChapterState
        assertFalse(d1.read)
        assertNull(d1.firstReadAt)
        assertEquals(overrideHlc, d1.hlc)
        assertEquals(ChapterProgress(0.75), d1.progress)
        val d2 = d.record(chapterRef(2)) as SyncRecord.ChapterState
        assertTrue(d2.read)
        assertEquals(now - 99_000, d2.firstReadAt)
        assertEquals("Custom", d2.chapterTitle)
        assertNull("Removed row in block must delete stored chapter", d.record(chapterRef(3)))

        // AccountExport also unpacks blocks returned on pull.
        val blockRemote = object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                service.remote.pull(deviceId, cursor, limit, blocks = true)
        }
        val exported = exportAccount(blockRemote, d.state()!!.deviceId)
        assertTrue(exported.chapterStates.any { it.chapterId == ch1 && !it.read })
        assertTrue(exported.chapterStates.any { it.chapterId == ch2 && it.chapterTitle == "Custom" })
        assertTrue(exported.chapterStates.none { it.chapterId == ch3 })
        service.customPullBlocks = null
    }

    @Test fun exhaustedFallbackListSearchStillReachesAndSendsLaterValidSingle() = runBlocking {
        // When every chapter of a fallback PutChapterMarks fails unnamed INVALID,
        // Search must still reach and send a valid single edit queued behind it so the bad list
        // can be proved unreadable and set aside.
        service.features = SyncFeatures(chapterMarks = true)
        val a = Device(1)
        a.sync()
        a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(10))
        val goodNovel = novelEdit(2)
        a.engine.queue(goodNovel)
        // Withdraw chapterMarks so the list falls back to single edits; reject all PutChapterState with unnamed INVALID.
        service.features = SyncFeatures()
        service.unreadable = { it is SyncEdit.PutChapterState }

        a.sync()

        assertNotNull("Valid single edit behind exhausted fallback list must be sent", service.record(goodNovel.target))
        val parked = a.outbox()
        assertEquals(10, parked.size)
        assertTrue("All 10 unreadable fallback chapters must be set aside as INVALID", parked.all { it.rejection == Rejection.INVALID })
    }

    @Test fun interruptedChunkedFullPullFollowedBySnapshotChangeRemovesOrphanedChunkRowsAndDetectsReset() = runBlocking {
        // After an expired cursor restarts a block full pull, crash after chunk 0
        // commits 200 rows; while away, the account changes (removing rows from chunk 0 and changing
        // epoch). Restarting with a fresh engine MUST bump generation, run accountReset(), and drop
        // orphaned rows from chunk 0!
        service.features = SyncFeatures(chapterMarks = true, blocks = true)
        val writer = Device(1)
        writer.sync()
        writer.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(250))
        writer.sync()

        val inner = newStore()
        var resetCalls = 0
        var committedChunks = 0
        var threw = false
        val trackingStore = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                if (!threw && committedChunks == 1) {
                    threw = true
                    throw IllegalStateException("Crash after chunk 0")
                }
                var wrote = 0
                val res = inner.transaction {
                    val wrapped = object : SyncTransaction by this {
                        override suspend fun put(record: SyncRecord, generation: Long) {
                            if (record is SyncRecord.ChapterState) wrote++
                            this@transaction.put(record, generation)
                        }
                        override suspend fun accountReset() {
                            resetCalls++
                            this@transaction.accountReset()
                        }
                    }
                    wrapped.block()
                }
                if (wrote >= 200) committedChunks++
                return res
            }
            override suspend fun clear() = inner.clear()
        }
        // Start settled on epoch 0 with an expired cursor -> triggers CURSOR_EXPIRED!
        inner.transaction {
            saveState(
                SyncState(
                    account = "owner",
                    deviceId = "dev_" + "d".repeat(26),
                    cursor = "c1.0.10",
                    fullResync = false,
                    generation = 2,
                    features = SyncFeatures(blocks = true),
                ),
            )
        }
        val d = Device(4, trackingStore)
        try {
            d.sync()
            fail("Expected crash after chunk 0")
        } catch (expected: IllegalStateException) {
            assertEquals("Crash after chunk 0", expected.message)
        }
        assertEquals(1, committedChunks)
        assertEquals(1, resetCalls)
        assertNotNull("Chunk 0 wrote chapter 1", inner.transaction { stored(chapterRef(1)) })
        assertTrue(inner.transaction { state()?.scanDirty } == true)
        assertEquals(1L, cursorEpoch(inner.transaction { state()?.previousCursor }))
        assertNull(inner.transaction { state()?.cursor })

        // Now account changes completely while device is down: snapshot has ONLY chapter 250 (chapters 1..249 gone!),
        // and epoch changes to 2!
        val keepOnly250 = service.record(chapterRef(250)) as SyncRecord.ChapterState
        val replacedRemote = object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse =
                PullResponse(
                    changes = listOf(keepOnly250),
                    cursor = "c1.2.${keepOnly250.seq}",
                    upToDate = true,
                    serverTime = now,
                    features = SyncFeatures(blocks = true),
                )
        }
        resetCalls = 0
        val dReopened = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), trackingStore, replacedRemote, { now }, Random(4))
        val report = dReopened.sync()
        assertTrue(report.fullResync)
        assertTrue("Epoch change across interrupted scan must invoke accountReset()", resetCalls >= 1)
        assertNull("Orphaned row from crashed chunk 0 MUST be removed", inner.transaction { stored(chapterRef(1)) })
        assertNull("Orphaned row 200 from crashed chunk 0 MUST be removed", inner.transaction { stored(chapterRef(200)) })
        assertNotNull("Surviving chapter 250 must remain", inner.transaction { stored(chapterRef(250)) })
        assertEquals("c1.2.${keepOnly250.seq}", inner.transaction { state()?.cursor })
        assertNull(inner.transaction { state()?.previousCursor })
        assertFalse(inner.transaction { state()?.scanDirty } == true)
    }

    @Test fun upgradePullFirstSettlesUnansweredPushThenPullsBeforeSendingWaitingPlaceAndCallsAccountResetOnEpochChange() = runBlocking {
        // Upgrade pull-first guard and preserved-epoch reset handling at engine level.
        val calls = ArrayList<String>()
        var accountResetCount = 0
        val inner = newStore()
        val store = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = inner.transaction {
                val wrapped = object : SyncTransaction by this {
                    override suspend fun accountReset() {
                        accountResetCount++
                        this@transaction.accountReset()
                    }
                }
                wrapped.block()
            }
            override suspend fun clear() = inner.clear()
        }
        val devId = "dev_" + "e".repeat(26)
        val remotePlace = SyncRecord.ChapterState(chapterId(1), novelId, "/c/1", false, progress = ChapterProgress(0.85), seq = 51, hlc = Hlc(now - 5, 0, "dev_other"))
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                calls += "push:${edits.map { it.edit.target.id }}"
                return PushResponse(
                    edits.map { e ->
                        val ch = e.edit as SyncEdit.PutChapterState
                        EditResult.Accepted(
                            EditResult.Outcome.APPLIED,
                            SyncRecord.ChapterState(ch.chapterId, ch.novelId, ch.chapterUrl, false, progress = ch.progress, seq = 52, hlc = e.hlc),
                        )
                    },
                    now,
                )
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                calls += "pull:${cursor ?: "null"}"
                return PullResponse(listOf(remotePlace), "c1.2.52", upToDate = true, serverTime = now)
            }
        }
        // State left by SyncSchema.upgrade on a previously settled device (epoch 1 -> restore moved account to epoch 2).
        inner.transaction {
            saveState(
                SyncState(
                    account = "owner",
                    deviceId = devId,
                    cursor = null,
                    fullResync = true,
                    generation = 3,
                    previousCursor = "c1.1.50",
                    pullFirst = true,
                ),
            )
            // One unanswered push (batch != null) for chapter 2 AND one unsent waiting place for chapter 1!
            val inFlight = enqueue(SyncEdit.PutChapterState(chapterId(2), novelId, "/c/2", progress = ChapterProgress(0.2)), Hlc(now - 20, 0, devId), null)
            replace(inFlight.copy(batch = "tok-old"))
            enqueue(SyncEdit.PutChapterState(chapterId(1), novelId, "/c/1", progress = ChapterProgress(0.45)), Hlc(now, 0, devId), null)
        }
        val eng = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, { now }, Random(5))
        eng.sync()

        // Order MUST be: settle unanswered tok-old FIRST -> upgrade pull (epoch 1 != 2 -> accountReset!) -> push waiting place!
        assertEquals(listOf("push:[${chapterId(2)}]", "pull:null", "push:[${chapterId(1)}]", "pull:c1.2.52"), calls)
        assertEquals(1, accountResetCount)
        assertFalse(inner.transaction { state()?.pullFirst } == true)
        assertNull(inner.transaction { state()?.previousCursor })
    }

    @Test fun chapterMarksSettlementChunksLargeListsAtomicallyAndCallsChapterAbsentWithoutStoredRow() = runBlocking {
        // Settle 250 chapters in bounded chunks (200 + 50), call chapterAbsent
        // for absent chapters with no stored row, and keep newer held replacements on stale replay!
        service.features = SyncFeatures(chapterMarks = true)
        val absentSeen = ArrayList<String>()
        val inner = newStore()
        var chunkTxWithSettling = 0
        val store = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = inner.transaction {
                val wrapped = object : SyncTransaction by this {
                    override suspend fun chapterAbsent(novelId: String, chapterId: String, chapterUrl: String) {
                        absentSeen += chapterUrl
                    }
                    override suspend fun <R> withSettlingOutboxPosition(position: Long, block: suspend SyncTransaction.() -> R): R {
                        chunkTxWithSettling++
                        val self = this
                        return this@transaction.withSettlingOutboxPosition(position) { self.block() }
                    }
                }
                wrapped.block()
            }
            override suspend fun clear() = inner.clear()
        }
        val a = Device(1, store)
        a.sync()
        // Mark chapters 0..4 (chapters 1..5) absent in service response!
        service.absentChapterMarks = { pos, _ -> pos in 0..4 }
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(250))
        a.sync()

        assertTrue("250-chapter list must settle in >1 bounded transaction", chunkTxWithSettling >= 1)
        assertEquals(listOf("/c/1", "/c/2", "/c/3", "/c/4", "/c/5"), absentSeen)
        assertNull(a.record(chapterRef(1)))
        assertEquals(true, (a.record(chapterRef(6)) as SyncRecord.ChapterState).read)
        assertEquals(true, (a.record(chapterRef(250)) as SyncRecord.ChapterState).read)
    }

    @Test fun pullNeededDefersReconciliationUntilAfterPullAndUsesReconcileChapter() = runBlocking {
        // pullNeeded must NOT project stale pre-pull records before the
        // required follow-up pull; unpulled empty-delta chapters reconcile strictly after pull via
        // reconcileChapter (never ending private marks), and survive a crash between settle & pull.
        service.features = SyncFeatures(chapterMarks = true, pushCursor = true)
        val a = Device(1)
        val b = Device(2)
        a.sync(); b.sync()
        a.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(25))
        a.sync(); b.sync()

        // A queues an older read=true mark on 1..25 at T+300 before B wins on 1..20 at T+500.
        now += 300
        a.engine.markChapters(novelId, read = true, ReadCause.BULK, marks(25))
        now += 200
        b.engine.markChapters(novelId, read = false, ReadCause.BULK, marks(20))
        b.sync()
        // A prefetches B's winners on 1..20 before pushing so the follow-up pull delta is empty for 1..20!
        a.engine.fetch()

        val inner = newStore()
        // Copy A's state, stored chapter rows, and queued mark list into a tracking store to observe exact
        // put vs reconcileChapter order without Kotlin receiver shadowing.
        val (st, copiedStored, copiedOutbox) = a.store.transaction {
            Triple(
                checkNotNull(state()),
                (1..25).mapNotNull { i -> stored(chapterRef(i)) },
                queued(0, 100),
            )
        }
        assertEquals(25, copiedStored.size)
        assertEquals(1, copiedOutbox.size)
        inner.transaction {
            saveState(st)
            for (row in copiedStored) put(row.record, row.generation)
            for (entry in copiedOutbox) {
                enqueue(
                    entry.edit, entry.hlc, entry.notBefore,
                    entry.queuedWallMillis, entry.requestEpoch, entry.unchangedIndices,
                )
            }
        }
        val events = ArrayList<String>()
        var failBeforePull = true
        val store = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = inner.transaction {
                val wrapped = object : SyncTransaction by this {
                    override suspend fun put(record: SyncRecord, generation: Long) {
                        if (record is SyncRecord.ChapterState) events += "put:${record.chapterUrl}:${record.read}"
                        this@transaction.put(record, generation)
                    }
                    override suspend fun reconcileChapter(record: SyncRecord.ChapterState, generation: Long) {
                        events += "reconcile:${record.chapterUrl}:${record.read}"
                        this@transaction.reconcileChapter(record, generation)
                    }
                }
                wrapped.block()
            }
            override suspend fun clear() = inner.clear()
        }
        service.forcePullNeeded = true
        var pullsSeen = 0
        val crashBeforePullRemote = object : SyncRemote by service.remote {
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                pull(deviceId, cursor, limit, blocks = false)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                if (failBeforePull) {
                    failBeforePull = false
                    throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Crash after settle before follow-up pull")
                }
                pullsSeen++
                events += "pull:$pullsSeen"
                val page = service.remote.pull(deviceId, cursor, limit, blocks)
                // On the real service, chapters 1..20 lost (unchanged seq) so the delta carries only 21..25!
                return page.copy(
                    changes = page.changes.filter { rec ->
                        rec !is SyncRecord.ChapterState || rec.chapterUrl !in (1..20).map { "/c/$it" }
                    },
                )
            }
        }
        val eng1 = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, crashBeforePullRemote, { now }, Random(9))
        try {
            eng1.sync()
            fail("Expected failure before follow-up pull")
        } catch (ex: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, ex.failure)
        }
        // Before follow-up pull: ZERO premature put() or reconcile() calls, and durable pending_reconcile holds all 25!
        assertTrue("No pre-pull projection allowed on pullNeeded: $events", events.isEmpty())
        assertTrue(inner.transaction { hasPendingReconcile() })

        // Restart with a fresh engine: pull MUST run (not skipped!) -> 21..25 arrive via put(), 1..20 reconcile via reconcileChapter()!
        val eng2 = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, crashBeforePullRemote, { now }, Random(10))
        eng2.sync()
        assertEquals(1, pullsSeen)
        assertFalse(inner.transaction { hasPendingReconcile() })
        val pullIdx = events.indexOf("pull:1")
        assertEquals("All projections must happen AFTER pull: $events", 0, pullIdx)
        for (i in 1..20) {
            assertTrue("Empty-delta chapter $i must use reconcileChapter: $events", "reconcile:/c/$i:false" in events)
            assertFalse("Empty-delta chapter $i must not use put: $events", "put:/c/$i:false" in events)
        }
        for (i in 21..25) {
            assertTrue("Pulled chapter $i must arrive via put: $events", "put:/c/$i:true" in events)
            assertFalse("Pulled chapter $i must be removed from pending_reconcile: $events", "reconcile:/c/$i:true" in events)
        }
    }

    @Test fun interruptedMultiChunkResetRunsAccountResetExactlyOncePerEpoch() = runBlocking {
        // Restarting in the same epoch after chunk 0 must NOT invoke
        // accountReset() a second time, while a subsequent restore to epoch 3 DOES invoke it once.
        service.features = SyncFeatures(blocks = true)
        val inner = newStore()
        var resetCalls = 0
        var committedChunks = 0
        var crashOnce = true
        val store = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                if (crashOnce && committedChunks == 1) {
                    crashOnce = false
                    throw IllegalStateException("Crash after chunk 0")
                }
                var wrote = 0
                val res = inner.transaction {
                    val wrapped = object : SyncTransaction by this {
                        override suspend fun put(record: SyncRecord, generation: Long) {
                            if (record is SyncRecord.ChapterState) wrote++
                            this@transaction.put(record, generation)
                        }
                        override suspend fun accountReset() {
                            resetCalls++
                            this@transaction.accountReset()
                        }
                    }
                    wrapped.block()
                }
                if (wrote >= 200) committedChunks++
                return res
            }
            override suspend fun clear() = inner.clear()
        }
        val devId = "dev_" + "f".repeat(26)
        inner.transaction {
            saveState(SyncState("owner", devId, cursor = "c1.1.10", fullResync = false, features = SyncFeatures(blocks = true)))
        }
        var currentEpoch = 2
        val remote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                PushResponse(emptyList(), now)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse = pull(deviceId, cursor, limit, false)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int, blocks: Boolean): PullResponse {
                if (cursor != null && cursorEpoch(cursor) != currentEpoch.toLong()) {
                    throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                }
                val rows = (1..250).map { ChapterBlockRow(chapterUrl = "/c/$it") }
                return PullResponse(
                    changes = emptyList(),
                    cursor = "c1.$currentEpoch.250",
                    upToDate = true,
                    serverTime = now,
                    blocks = listOf(ChapterBlock(novelId, 250, true, Hlc(now - 10_000, 0, "dev_other"), chapters = rows)),
                    features = SyncFeatures(blocks = true),
                )
            }
        }
        try {
            SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, { now }, Random(1)).fetch()
            fail("Expected crash after chunk 0")
        } catch (ex: IllegalStateException) {
            assertEquals("Crash after chunk 0", ex.message)
        }
        assertEquals("First epoch 1->2 transition runs accountReset once", 1, resetCalls)
        assertEquals(2L, cursorEpoch(inner.transaction { state()?.previousCursor }))

        // Restart in SAME epoch 2: must NOT run accountReset a second time!
        SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, { now }, Random(2)).fetch()
        assertEquals("Restart in same epoch 2 must NOT run accountReset again", 1, resetCalls)

        // Subsequent restore to epoch 3 DOES run accountReset once more!
        currentEpoch = 3
        SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, { now }, Random(3)).fetch()
        assertEquals("Epoch 2->3 transition must run accountReset once", 2, resetCalls)
    }

    @Test fun ordinarySyncChecksTheEpochAndOnlyPushesRealChangesAfterRestore() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val phone = Device(1)
        phone.sync()
        val epoch = checkNotNull(phone.state()?.currentEpoch())
        phone.store.transaction {
            queueChapterMarks(
                novelId, read = false, ReadCause.BULK, marks(12), wallNow = now,
                requestEpoch = epoch, unchangedChapterUrls = (2..12).map { "/c/$it" }.toSet(),
            )
            queueWithRequestOrigin(
                SyncEdit.PutChapterState(chapterId(13), novelId, "/c/13", ReadIntent(false, ReadCause.BULK)),
                wallNow = now + 1, requestEpoch = epoch, unchangedIndices = ALL_UNCHANGED_MASK,
            )
        }
        service.reset()
        phone.restart()
        service.calls.clear()
        phone.sync()
        assertEquals("pull", service.calls.first())
        assertTrue(service.pushes.all { it.chapterMarks == null })
        val sent = service.pushes.flatMap { it.edits }.map { it.edit.target }
        assertEquals(listOf(chapterRef(1)), sent)
        assertTrue(phone.outbox().isEmpty())
    }

    @Test fun aFailedEpochCheckDoesNotSendOrDiscardAnUnchangedRequest() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val phone = Device(1)
        phone.sync()
        phone.store.transaction {
            queueChapterMarks(
                novelId, read = false, ReadCause.BULK, marks(10), wallNow = now,
                requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = (1..10).map { "/c/$it" }.toSet(),
            )
        }
        service.failPull = service.pulls + 1
        try {
            phone.sync()
            fail("The epoch check failed")
        } catch (failure: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
        }
        assertTrue(service.pushes.isEmpty())
        assertNull(phone.outbox().single().batch)
        phone.sync()
        assertNotNull(service.pushes.single().chapterMarks)
    }

    @Test fun unchangedListChecksAgainBeforeEveryRepeatWithoutChangingItsTokenOrTime() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val phone = Device(1)
        phone.sync()
        val at = now - 10_000
        phone.store.transaction {
            queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(10), wallNow = at,
                requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = marks(10).map { it.chapterUrl }.toSet(),
            )
        }
        service.failPushes.addAll(listOf(RemoteFailure.UNAVAILABLE, RemoteFailure.ACCOUNT_UNAVAILABLE))
        service.loseNextPushAnswer = true
        repeat(4) { attempt ->
            service.calls.clear()
            try {
                phone.sync()
                assertEquals(3, attempt)
            } catch (failure: SyncRemoteException) {
                assertTrue(attempt < 3)
                assertEquals(if (attempt == 1) RemoteFailure.ACCOUNT_UNAVAILABLE else RemoteFailure.UNAVAILABLE, failure.failure)
            }
            assertEquals("pull", service.calls.first())
            assertEquals(attempt + 1, service.pushes.size)
            assertEquals(service.pushes.first(), service.pushes.last())
            assertEquals(at, service.pushes.last().chapterMarks?.hlc?.wallMillis)
            now += 5_000
            phone.restart()
        }
        assertTrue(phone.outbox().isEmpty())
    }

    @Test fun mixedMarksFollowVisibleChangesAndEachTapGetsItsOwnStamp() = runBlocking {
        newStore().transaction {
            val device = "dev_" + "a".repeat(26)
            val floor = Hlc(now + 50, 2, "other")
            saveState(SyncState("owner", device, floor = floor, features = SyncFeatures(chapterMarks = true)))
            val first = queueChapterMarks(novelId, true, ReadCause.BULK, marks(20), wallNow = now).single()
            val mixed = queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(21), wallNow = now + 10,
                requestEpoch = "1", unchangedChapterUrls = setOf("/c/21"),
            ).single()
            assertTrue(first.hlc > floor)
            assertTrue(mixed.hlc > first.hlc)
            val taps = List(2) {
                queueChapterMarks(
                    novelId, false, ReadCause.BULK, marks(21), wallNow = now + 10,
                    requestEpoch = "1", unchangedChapterUrls = marks(21).map { it.chapterUrl }.toSet(),
                ).single().hlc
            }
            assertTrue(taps.first() > mixed.hlc)
            assertTrue(taps.last() > taps.first())
            saveState(checkNotNull(state()).copy(serverTime = now, wallAtServerTime = now))
            val monotonic = queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(1), wallNow = now - 5_000,
                monotonicNow = 3_000, generation = 1, anchor = MonotonicAnchor(now, now, 1_000, 1),
                requestEpoch = "1", unchangedChapterUrls = setOf("/c/1"),
            ).single()
            assertEquals(now + 2_000, monotonic.hlc.wallMillis)
        }
    }

    @Test fun aLaterFloorOnlyAdvancesGenuineMembersOfAnOlderTap() = runBlocking {
        newStore().transaction {
            val device = "dev_" + "a".repeat(26)
            val tap = Hlc(now, 1, device)
            val floor = Hlc(now + 1_000, 3, "other")
            saveState(SyncState("owner", device, floor = floor, lastQueued = tap, features = SyncFeatures(chapterMarks = true)))
            val edits = queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(21), wallNow = now,
                requestEpoch = "1", unchangedChapterUrls = marks(11).map { it.chapterUrl }.toSet(), requestStamp = tap,
            )
            assertEquals(tap, edits.single { it.requestEpoch != null }.hlc)
            assertTrue(edits.single { it.requestEpoch == null }.hlc > floor)
        }
    }

    @Test fun aFailedPushOfOnlyUnchangedMarksDoesNotReplayOverAReset() = runBlocking {
        for (asList in listOf(true, false)) {
            service.features = SyncFeatures(chapterMarks = asList)
            val phone = Device(if (asList) 1 else 2)
            phone.sync()
            phone.store.transaction {
                queueChapterMarks(
                    novelId, false, ReadCause.BULK, marks(10), wallNow = now,
                    requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = marks(10).map { it.chapterUrl }.toSet(),
                )
            }
            service.pushes.clear()
            service.failPushes.add(RemoteFailure.UNAVAILABLE)
            try {
                phone.sync()
                fail("Expected failed send")
            } catch (failure: SyncRemoteException) {
                assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
            }
            service.reset()
            phone.restart()
            phone.sync()
            assertEquals(1, service.pushes.size)
            assertNull(service.record(chapterRef(1)))
            assertTrue(phone.outbox().isEmpty())
        }
    }

    @Test fun resetKeepsAMixedSinglesTokenAndDropsARequestOnlySliceAheadOfARealEdit() = runBlocking {
        newStore().transaction {
            saveState(SyncState("owner", "dev_" + "m".repeat(26), features = SyncFeatures(chapterMarks = true)))
            val singles = queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(2), wallNow = now,
                requestEpoch = "1", unchangedChapterUrls = setOf("/c/1"),
            ).map { it.copy(batch = "both") }
            for (entry in singles) replace(entry)
            val list = queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(41, 3), wallNow = now,
                requestEpoch = "1", unchangedChapterUrls = marks(40, 3).map { it.chapterUrl }.toSet(),
            ).single()
            replace(list.copy(fallback = true, batch = "requests", batchSize = 40))
            dropPreResetRequests("2")
            assertEquals(singles, unanswered())
            val tail = queued(0, 10).last()
            assertNull(tail.batch)
            assertNull(tail.requestEpoch)
            assertEquals(0, tail.batchSize)
            assertEquals(marks(1, 43), (tail.edit as SyncEdit.PutChapterMarks).chapters)
        }
    }

    @Test fun changedOwnershipFiltersTheTailButNeverChangesAnUnansweredPush() = runBlocking {
        val delegate = newStore()
        val blocked = mutableSetOf<String>()
        val saved = mutableListOf<QueuedEdit>()
        val guarded = object : SyncStore by delegate {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T = delegate.transaction {
                block(object : SyncTransaction by this {
                    override suspend fun recheckChapters(entries: List<QueuedEdit>): Boolean {
                        assertTrue(entries.none { it.batch != null })
                        val entry = entries.single()
                        val list = entry.edit as SyncEdit.PutChapterMarks
                        val hold = list.chapters.indices.filterTo(HashSet()) { list.chapters[it].chapterUrl in blocked }
                        if (hold.isEmpty()) return false
                        val rest = entry.splitChapterMarks(hold) { _, member ->
                            saved += decodeHeldChapter(member.encodeHeldChapter())
                        }
                        if (rest == null) dequeue(listOf(entry.position)) else replace(rest)
                        return true
                    }
                })
            }
        }
        service.features = SyncFeatures(chapterMarks = true)
        val phone = Device(1, guarded)
        phone.sync()
        phone.engine.markChapters(novelId, false, ReadCause.BULK, marks(43))
        phone.store.transaction {
            replace(queued(0, 1).single().copy(fallback = true))
        }
        service.features = SyncFeatures()
        service.loseNextPushAnswer = true
        blocked += "/c/1"
        try {
            phone.sync()
            fail("Expected lost answer")
        } catch (failure: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
        }
        blocked += listOf("/c/2", "/c/42")
        phone.restart()
        phone.sync()
        assertEquals((2..41).map(::chapterRef), service.pushes.first().edits.map { it.edit.target })
        assertEquals(service.pushes.first(), service.pushes[1])
        assertEquals(listOf(chapterRef(43)), service.pushes.drop(2).flatMap { it.edits }.map { it.edit.target })
        assertEquals(listOf("/c/1", "/c/42"), saved.map {
            (it.edit as SyncEdit.PutChapterMarks).chapters.single().chapterUrl
        })
        assertTrue(phone.outbox().isEmpty())
    }

    @Test fun resetBeforeLostSliceReplayKeepsTheFrozenEditsAndOnlyTheGenuineTail() = runBlocking {
        service.features = SyncFeatures(chapterMarks = true)
        val phone = Device(1)
        phone.sync()
        phone.store.transaction {
            queueChapterMarks(
                novelId, false, ReadCause.BULK, marks(42), wallNow = now,
                requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = marks(40, start = 2).map { it.chapterUrl }.toSet(),
            )
        }
        service.features = SyncFeatures()
        service.loseNextPushAnswer = true
        try {
            phone.sync()
            fail("Expected lost answer")
        } catch (failure: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, failure.failure)
        }
        service.reset()
        phone.restart()
        phone.sync()
        assertEquals(40, service.pushes.first().edits.size)
        assertEquals(service.pushes.first(), service.pushes[1])
        assertEquals(listOf(chapterRef(42)), service.pushes.drop(2).flatMap { it.edits }.map { it.edit.target })
        assertTrue(phone.outbox().isEmpty())
    }

    @Test fun throttleChecksForResetBeforeSmallerSinglesOrFallbackSliceInTheSameSync() = runBlocking {
        for (asList in listOf(false, true)) {
            service.features = SyncFeatures(chapterMarks = asList)
            val phone = Device(if (asList) 1 else 2)
            phone.sync()
            phone.store.transaction {
                queueChapterMarks(
                    novelId, false, ReadCause.BULK, marks(10), wallNow = now,
                    requestEpoch = checkNotNull(state()?.currentEpoch()), unchangedChapterUrls = marks(10).map { it.chapterUrl }.toSet(),
                )
            }
            service.features = SyncFeatures() // A queued list now goes as a fallback slice.
            service.allowance = 1
            service.beforePush = { service.beforePush = null; service.reset() }
            service.pushes.clear()
            phone.sync()
            assertEquals(10, service.pushes.single().edits.size)
            assertNull(service.record(chapterRef(1)))
            assertTrue(phone.outbox().isEmpty())
        }
    }

    @Test fun epochResetDropsUnfrozenPreResetUnchangedRequestsWhileKeepingGenuineAndFrozenEdits() = runBlocking {
        // Epoch reset invalidates unfrozen pre-reset unchanged requests while preserving genuine and frozen edits.
        val store = newStore()
        val devId = "dev_" + "g".repeat(26)
        store.transaction {
            saveState(SyncState("owner", devId, cursor = "c1.1.10", fullResync = false, features = SyncFeatures(chapterMarks = true)))
            // 1. All-unchanged PutChapterMarks from epoch 1 -> MUST be dropped!
            queueChapterMarks(
                novelId, read = false, ReadCause.BULK, marks(12), wallNow = now,
                requestEpoch = "1", unchangedChapterUrls = (1..12).map { "/c/$it" }.toSet(),
            )
            // 2. Mixed PutChapterMarks from epoch 1: chapters 1..3 genuinely changed, 4..12 unchanged -> strip 4..12, keep 1..3 in fallback!
            queueChapterMarks(
                novelId, read = false, ReadCause.BULK, (101..112).map { ChapterMark("/c/$it") }, wallNow = now + 1,
                requestEpoch = "1", unchangedChapterUrls = (104..112).map { "/c/$it" }.toSet(),
            )
            // 3. All-unchanged PutChapterState single from epoch 1 -> MUST be dropped!
            queueWithRequestOrigin(
                SyncEdit.PutChapterState(chapterId(200), novelId, "/c/200", ReadIntent(false, ReadCause.BULK)),
                wallNow = now + 2, requestEpoch = "1", unchangedIndices = ALL_UNCHANGED_MASK,
            )
            // 4. Frozen in-flight mixed PutChapterMarks (batch != null) -> MUST stay frozen!
            val frozen = queueChapterMarks(
                novelId, read = false, ReadCause.BULK, (301..310).map { ChapterMark("/c/$it") }, wallNow = now + 3,
                requestEpoch = "1", unchangedChapterUrls = (302..310).map { "/c/$it" }.toSet(),
            ).single()
            replace(frozen.copy(batch = "tok-frozen"))
            // 5. Post-reset unchanged request from epoch 2 -> MUST stay!
            queueWithRequestOrigin(
                SyncEdit.PutChapterState(chapterId(400), novelId, "/c/400", ReadIntent(false, ReadCause.BULK)),
                wallNow = now + 4, requestEpoch = "2", unchangedIndices = ALL_UNCHANGED_MASK,
            )
            // 6. Genuine edit (requestEpoch == null) -> MUST stay!
            queue(SyncEdit.PutCategory("cat_keep", "Keep", 0, false), now + 5)

            dropPreResetRequests("2")
        }
        val remaining = store.transaction { queued(0, 100) }
        assertEquals(4, remaining.size)
        val mixed = remaining[0]
        assertTrue(mixed.fallback)
        assertNull(mixed.requestEpoch)
        assertEquals(listOf("/c/101", "/c/102", "/c/103"), (mixed.edit as SyncEdit.PutChapterMarks).chapters.map { it.chapterUrl })
        assertEquals("tok-frozen", remaining[1].batch)
        assertEquals("/c/400", (remaining[2].edit as SyncEdit.PutChapterState).chapterUrl)
        assertEquals("cat_keep", (remaining[3].edit as SyncEdit.PutCategory).categoryId)
    }

    @Test fun placeQueuedDuringListSettlementWaitsForNextRoundLookAndEstablishedKeepsPullFirstMidForcedScan() = runBlocking {
        // Part A round-2 Findings 6 & 7 at engine level:
        // (a) Place queued between settlement chunks of a 401-chapter list must wait for Round 2's look() pull.
        val inner = newStore()
        val devId = "dev_" + "h".repeat(26)
        val calls = ArrayList<String>()
        var injectedPlace = false
        val ch402 = chapterId(402)
        val remotePlace = SyncRecord.ChapterState(ch402, novelId, "/c/402", false, progress = ChapterProgress(0.85), seq = 500, hlc = Hlc(now - 50, 0, "dev_other"))
        val remote = object : SyncRemote {
            var head = 1L
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                push(deviceId, clientToken, edits, null, null, null)
            override suspend fun push(
                deviceId: String,
                clientToken: String,
                edits: List<StampedEdit>,
                hiddenLock: StampedHiddenLock?,
                cursor: String?,
                chapterMarks: ChapterMarks?,
            ): PushResponse {
                if (chapterMarks != null) {
                    calls += "list"
                    val firstSeq = head + 1
                    head += chapterMarks.chapters.size
                    return PushResponse(
                        emptyList(), now,
                        chapterMarks = ChapterMarksResult.Applied(ChapterMarksApplied(seqs = SeqRange(firstSeq, head))),
                        cursor = "c1.1.$head",
                        features = SyncFeatures(chapterMarks = true, pushCursor = true),
                    )
                }
                calls += "place"
                val e = edits.single()
                val ch = e.edit as SyncEdit.PutChapterState
                head++
                return PushResponse(
                    listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, SyncRecord.ChapterState(ch.chapterId, ch.novelId, ch.chapterUrl, false, progress = ch.progress, seq = head, hlc = e.hlc))),
                    now,
                    cursor = "c1.1.$head",
                    features = SyncFeatures(chapterMarks = true, pushCursor = true),
                )
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                calls += "pull"
                return PullResponse(listOf(remotePlace), "c1.1.500", upToDate = true, serverTime = now, features = SyncFeatures(chapterMarks = true, pushCursor = true))
            }
        }
        val interceptingStore = object : SyncStore {
            override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                var wroteChapters = 0
                val res = inner.transaction {
                    val wrapped = object : SyncTransaction by this {
                        override suspend fun put(record: SyncRecord, generation: Long) {
                            if (record is SyncRecord.ChapterState) wroteChapters++
                            this@transaction.put(record, generation)
                        }
                        override suspend fun <R> withSettlingOutboxPosition(position: Long, block: suspend SyncTransaction.() -> R): R {
                            val self = this
                            return this@transaction.withSettlingOutboxPosition(position) { self.block() }
                        }
                    }
                    wrapped.block()
                }
                if (!injectedPlace && wroteChapters >= 200) {
                    injectedPlace = true
                    inner.transaction {
                        queue(SyncEdit.PutChapterState(ch402, novelId, "/c/402", progress = ChapterProgress(0.45)), now + 10)
                    }
                }
                return res
            }
            override suspend fun clear() = inner.clear()
        }
        inner.transaction {
            saveState(SyncState("owner", devId, cursor = "c1.1.1", fullResync = false, features = SyncFeatures(chapterMarks = true, pushCursor = true)))
            queueChapterMarks(novelId, read = true, ReadCause.BULK, marks(401), wallNow = now)
        }
        val eng = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), interceptingStore, remote, { now }, Random(7))
        eng.sync()
        assertTrue(injectedPlace)
        val listIdx = calls.indexOf("list")
        val pullIdx = calls.indexOf("pull")
        val placeIdx = calls.indexOf("place")
        assertTrue("Expected list -> pull -> place, got $calls", listIdx == 0 && pullIdx in 1 until placeIdx)

        // (b) Established v43 phone interrupted mid-CURSOR_EXPIRED full pull keeps pullFirst = true!
        val st2 = newStore()
        val dev2 = "dev_" + "i".repeat(26)
        st2.transaction {
            saveState(SyncState("owner", dev2, cursor = "c1.1.10", fullResync = false))
        }
        var failPage2 = true
        val calls2 = ArrayList<String>()
        val scanRemote = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = Unit
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
                calls2 += "push"
                val e = edits.single()
                val ch = e.edit as SyncEdit.PutChapterState
                return PushResponse(
                    listOf(EditResult.Accepted(EditResult.Outcome.APPLIED, SyncRecord.ChapterState(ch.chapterId, ch.novelId, ch.chapterUrl, false, progress = ch.progress, seq = 501, hlc = e.hlc))),
                    now,
                )
            }
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
                calls2 += "pull:${cursor ?: "null"}"
                if (cursor == "c1.1.10") throw SyncRemoteException(RemoteFailure.CURSOR_EXPIRED)
                if (cursor == null) {
                    return PullResponse(listOf(SyncRecord.Category("cat1", "Cat", 0, false, 1, Hlc(1, 0, "o"))), "c1.1.1.500", upToDate = false, serverTime = now)
                }
                if (failPage2) {
                    failPage2 = false
                    throw SyncRemoteException(RemoteFailure.UNAVAILABLE, "Interrupted mid forced scan")
                }
                return PullResponse(listOf(remotePlace), "c1.1.500", upToDate = true, serverTime = now)
            }
        }
        try {
            SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), st2, scanRemote, { now }, Random(8)).fetch()
            fail("Expected page 2 failure")
        } catch (ex: SyncRemoteException) {
            assertEquals(RemoteFailure.UNAVAILABLE, ex.failure)
        }
        assertTrue("Established device must persist pullFirst = true across interrupted forced scan", st2.transaction { state()?.pullFirst } == true)

        // Queue a waiting local place and restart with a fresh engine: MUST finish full pull BEFORE pushing place!
        st2.transaction { queue(SyncEdit.PutChapterState(ch402, novelId, "/c/402", progress = ChapterProgress(0.45)), now + 20) }
        calls2.clear()
        SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), st2, scanRemote, { now }, Random(9)).sync()
        assertEquals(listOf("pull:c1.1.1.500", "push", "pull:c1.1.500"), calls2)
        assertFalse(st2.transaction { state()?.pullFirst } == true)
    }
}

/** Runs every [ChapterMarksEngineTest] scenario against a real SQLite [SqlSyncStore]. */
class SqlChapterMarksEngineTest : ChapterMarksEngineTest() {
    override fun newStore(): SyncStore = SqliteSyncStore()
}
