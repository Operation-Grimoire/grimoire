package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.local.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChapterMergeTest {
    @Test fun anUnfinishedItemOrPixelOffsetCountsAsReaderState() {
        val row = entity(1, "/one", "One")
        val item = row.copy(readAnchorItemIndex = 1)
        assertFalse(item.hasReaderState(emptySet()))
        assertTrue(item.hasReaderState(setOf(row.id)))
        assertTrue(row.copy(readAnchorItemOffset = 23).hasReaderState(setOf(row.id)))
    }

    @Test fun addingAPrologueBeforeStableAddressesDoesNotFreezeAnOrdinaryBook() {
        val old = (1..3000).map { n ->
            entity(n.toLong(), "/story/$n", LongNovel.title(n), read = n <= 2000).copy(chapterNumber = n.toFloat())
        }
        val listed = listOf(chapter("/prologue", "Prologue").copy(chapterNumber = 1f)) +
            old.map { chapter(it.url, it.name).copy(chapterNumber = it.chapterNumber + 1) } +
            chapter("/ending", "Ending").copy(chapterNumber = 3002f)
        val plan = planChapterRefresh(1, old, listed)
        assertNull("Deleting ${plan.reconcile.deleteIds.size} stable rows", plan.refusal)
        old.forEachIndexed { i, row -> assertSame(row, plan.merge.priors[i + 1]) }
        assertEquals(listOf(0, 3001), plan.new)
    }

    @Test fun anInterludeRenumberedDuringASiteMoveDoesNotLoseItsDownload() {
        val old = (1..30).map { n ->
            entity(n.toLong(), "/old/$n", if (n == 15) "Dawn" else "Scene $n")
                .copy(chapterNumber = n.toFloat(), downloadStatus = if (n == 15) 3 else 0)
        }
        val listed = old.map { chapter("/new/${it.id}", it.name)
            .copy(chapterNumber = if (it.id == 15L) 14.5f else it.chapterNumber) }
        val plan = planChapterRefresh(1, old, listed)
        assertTrue("Accepted deletion of ${plan.reconcile.deleteIds}",
            plan.refusal != null || plan.merge.priors[14]?.id == 15L)
    }

    @Test fun renumberingRepeatedTitlesCannotShiftAReadFlagOffItsStableLink() {
        val old = (1..4).map { n ->
            entity(n.toLong(), "/part/$n", "Interlude", read = n == 2).copy(chapterNumber = n.toFloat())
        }
        val listed = old.drop(1).map { chapter(it.url, it.name).copy(chapterNumber = it.chapterNumber - 1) }
        val plan = planChapterRefresh(1, old, listed)
        assertTrue("Rows now target ${plan.merge.priors.map { it?.id }}",
            plan.refusal != null || plan.merge.priors == old.drop(1))
    }

    @Test fun anOrdinaryListRecoversAfterRefusalAndFollowsThreeThousandNewAddresses() {
        val old = LongNovel.august(3000).mapIndexed { i, ch ->
            entity(i + 1L, ch.url, ch.name, read = i < 2900).copy(chapterNumber = ch.chapterNumber)
        }
        val today = LongNovel.december()
        val refused = planChapterRefresh(1, old, today.take(100))
        assertTrue(refused.refusal != null && refused.new.isEmpty())
        assertEquals(UpdateProblem.CHAPTERS_GONE, updateProblemFor(requireNotNull(refused.refusal)))
        val good = planChapterRefresh(1, old, today)
        assertNull(good.refusal)
        old.forEachIndexed { i, row -> assertSame(row, good.merge.priors[i]) }
        assertEquals(today.size - old.size, good.new.size)
    }

    @Test fun aRetitleRemovalAndUnnumberedMoveLeaveOtherRowsAlone() {
        val old = listOf("Start", "Gone", "Dawn", "Noon").mapIndexed { i, name ->
            entity(i + 1L, "/$i", name, read = i != 1).copy(chapterNumber = -1f)
        }
        val listed = listOf(chapter("/0", "New title"), chapter("/dawn", "Dawn"), chapter("/noon", "Noon"))
            .map { it.copy(chapterNumber = -1f) }
        val plan = planChapterRefresh(1, old, listed)
        assertNull(plan.refusal)
        assertEquals(listOf(2L), plan.reconcile.deleteIds)
        assertEquals(listOf(1L, 3L, 4L), plan.merge.priors.map { it?.id })
    }

    @Test
    fun hidingTheLastTitleAtTheSameAddressCannotDeleteTheSavedChapter() {
        val saved = (1..30).map { n ->
            entity(n.toLong(), "/$n", if (n == 30) "Sunrise" else "Chapter $n", read = n == 30)
                .copy(chapterNumber = n.toFloat(), downloadStatus = if (n == 30) 3 else 0)
        }
        val listed = saved.map { row ->
            chapter(row.url, if (row.id == 30L) "Subscribers only" else row.name, locked = row.id == 30L)
                .copy(chapterNumber = row.chapterNumber)
        }
        val plan = planChapterRefresh(1, saved, listed)
        assertTrue("Would delete saved rows ${plan.reconcile.deleteIds}",
            plan.refusal != null || 30L !in plan.reconcile.deleteIds)
    }

    @Test fun aRelockedUniqueChapterRetainsItsRowAndItsPlace() {
        val old = entity(7, "/7", "Sunrise", read = true).copy(downloadStatus = 3, readAnchorItemIndex = 12)
        val plan = planChapterRefresh(1, listOf(old), listOf(chapter("/7", "Subscribers only", locked = true)))
        assertNull(plan.refusal)
        assertSame(old, plan.merge.priors.single())
        assertTrue(plan.reconcile.updates.single().locked)
    }

    @Test
    fun aSlowBackgroundAnswerCannotRemoveTheNewlySavedEnding() = kotlinx.coroutines.runBlocking {
        val requests = ChapterRequests()
        val earlier = (1..30).map { chapter("/$it", "Chapter $it") }
        val latest = earlier + chapter("/31", "Ending")
        var rows = earlier.mapIndexed { i, c -> entity(i + 1L, c.url, c.name) }
        requests.fetch(42, "book") { background ->
            requests.fetch(42, "book") { manual ->
                manual.apply {
                    val plan = planChapterRefresh(1, rows, latest)
                    rows += plan.reconcile.inserts.single().copy(id = 31, downloadStatus = 3)
                    ChapterRefresh.Applied(emptyList())
                }
            }
            val late = background.apply {
                val plan = planChapterRefresh(1, rows, earlier)
                rows = rows.filterNot { it.id in plan.reconcile.deleteIds }
                ChapterRefresh.Applied(emptyList())
            }
            assertEquals(ChapterRefresh.Superseded, late)
        }
        assertEquals(31, rows.size)
        assertEquals(3, rows.last().downloadStatus)
    }

    @Test
    fun anotherBookOrANewerRefusalDoesNotInvalidateAGoodAnswer() = kotlinx.coroutines.runBlocking {
        val requests = ChapterRequests()
        requests.fetch(42, "book") { earlier ->
            requests.fetch(43, "book") { it.apply { ChapterRefresh.Applied(emptyList()) } }
            requests.fetch(42, "book") { it.apply { ChapterRefresh.Refused(ISSUE_NO_CHAPTERS) } }
            assertTrue(earlier.apply { ChapterRefresh.Applied(emptyList()) } is ChapterRefresh.Applied)
        }
    }

    private fun entity(
        id: Long,
        url: String,
        name: String = "Chapter $id",
        read: Boolean = false,
        readProgress: Float = 0f,
    ) = ChapterEntity(
        id = id,
        novelId = 1L,
        url = url,
        name = name,
        read = read,
        readProgress = readProgress,
    )

    private fun chapter(url: String, name: String, locked: Boolean = false) =
        Chapter(url = url, name = name, locked = locked)

    @Test
    fun appendAtEnd_keepsStateAndLeavesNewUnmatched() {
        val existing = listOf(
            entity(1, "u/1", "One", read = true),
            entity(2, "u/2", "Two"),
        )
        val fetched = listOf(
            chapter("u/1", "One"),
            chapter("u/2", "Two"),
            chapter("u/3", "Three"),
        )
        val merge = matchChapters(existing, fetched)
        assertSame(existing[0], merge.priors[0])
        assertSame(existing[1], merge.priors[1])
        assertNull(merge.priors[2])
        assertEquals(2, merge.matchedByUrl)
        assertEquals(0, merge.matchedByName)
        assertEquals(0, merge.droppedRead)
    }

    @Test
    fun insertAtBeginning_stableUrls_newChapterStartsFresh() {
        val existing = listOf(
            entity(1, "u/ch-one", "One", read = true),
            entity(2, "u/ch-two", "Two", read = true),
        )
        val fetched = listOf(
            chapter("u/prologue", "Prologue"),
            chapter("u/ch-one", "One"),
            chapter("u/ch-two", "Two"),
        )
        val merge = matchChapters(existing, fetched)
        assertNull(merge.priors[0])
        assertSame(existing[0], merge.priors[1])
        assertSame(existing[1], merge.priors[2])
        assertEquals(0, merge.droppedRead)
    }

    @Test
    fun urlDrift_uniqueNames_rescuedByNamePass() {
        val existing = listOf(
            entity(1, "u/old-1", "One", read = true, readProgress = 1f),
            entity(2, "u/old-2", "Two", read = true),
            entity(3, "u/old-3", "Three"),
        )
        val fetched = listOf(
            chapter("u/new-1", "One"),
            chapter("u/new-2", "Two"),
            chapter("u/new-3", "Three"),
        )
        val merge = matchChapters(existing, fetched)
        assertSame(existing[0], merge.priors[0])
        assertSame(existing[1], merge.priors[1])
        assertSame(existing[2], merge.priors[2])
        assertEquals(0, merge.matchedByUrl)
        assertEquals(3, merge.matchedByName)
        assertEquals(0, merge.droppedRead)
    }

    @Test
    fun urlDriftWithInsertedPrologue_existingKeepState_prologueFresh() {
        val existing = listOf(
            entity(1, "u/old-1", "One", read = true),
            entity(2, "u/old-2", "Two"),
        )
        val fetched = listOf(
            chapter("u/new-0", "Prologue"),
            chapter("u/new-1", "One"),
            chapter("u/new-2", "Two"),
        )
        val merge = matchChapters(existing, fetched)
        assertNull(merge.priors[0])
        assertSame(existing[0], merge.priors[1])
        assertSame(existing[1], merge.priors[2])
        assertEquals(2, merge.matchedByName)
    }

    @Test
    fun duplicateNames_neverMatchedByName() {
        val existing = listOf(
            entity(1, "u/old-1", "Chapter", read = true),
            entity(2, "u/old-2", "Chapter", read = true),
        )
        val fetched = listOf(
            chapter("u/new-1", "Chapter"),
            chapter("u/new-2", "Chapter"),
        )
        val merge = matchChapters(existing, fetched)
        assertNull(merge.priors[0])
        assertNull(merge.priors[1])
        assertEquals(0, merge.matchedByName)
        assertEquals(2, merge.droppedRead)
    }

    @Test
    fun blankNames_neverMatchedByName() {
        val existing = listOf(entity(1, "u/old-1", "", read = true))
        val fetched = listOf(chapter("u/new-1", ""))
        val merge = matchChapters(existing, fetched)
        assertNull(merge.priors[0])
        assertEquals(1, merge.droppedRead)
    }

    @Test
    fun urlMatchWins_namePassOnlySeesLeftovers() {
        // "Two" was renamed to "One" upstream while a genuinely new "One" URL
        // appeared: the URL match must claim the existing row first so the
        // name pass cannot reassign it.
        val existing = listOf(entity(1, "u/1", "One", read = true))
        val fetched = listOf(
            chapter("u/1", "Renamed"),
            chapter("u/9", "One"),
        )
        val merge = matchChapters(existing, fetched)
        assertSame(existing[0], merge.priors[0])
        assertNull(merge.priors[1])
        assertEquals(1, merge.matchedByUrl)
        assertEquals(0, merge.matchedByName)
    }

    @Test
    fun whitespaceInNames_trimmedForMatching() {
        val existing = listOf(entity(1, "u/old", " One ", read = true))
        val fetched = listOf(chapter("u/new", "One"))
        val merge = matchChapters(existing, fetched)
        assertSame(existing[0], merge.priors[0])
        assertEquals(1, merge.matchedByName)
    }

    @Test
    fun emptyExisting_allFetchedFresh() {
        val merge = matchChapters(emptyList(), listOf(chapter("u/1", "One")))
        assertNull(merge.priors[0])
        assertEquals(0, merge.matchedByUrl)
        assertEquals(0, merge.droppedRead)
    }

    @Test
    fun reconcilePlan_appendedChapterInsertsOnly_unchangedRowsAreNotWritten() {
        val existing = listOf(
            entity(1, "u/1", "One", read = true),
            entity(2, "u/2", "Two"),
        )
        val fetched = listOf(
            chapter("u/1", "One"),
            chapter("u/2", "Two"),
            chapter("u/3", "Three"),
        )
        val plan = buildReconcilePlan(1L, existing, fetched, matchChapters(existing, fetched))

        assertTrue(plan.updates.isEmpty())
        // Nothing dropped.
        assertEquals(emptyList<Long>(), plan.deleteIds)
        // Only the genuinely new chapter is inserted, with a fresh (id == 0) row.
        assertEquals(1, plan.inserts.size)
        assertEquals("u/3", plan.inserts.single().url)
        assertEquals(0L, plan.inserts.single().id)
    }

    @Test
    fun reconcilePlan_urlDrift_updatesRowUrlInPlace_noDelete() {
        // Url changed but the name is unique, so the name pass rescues the row:
        // it must be updated in place (keeping id 1 and its downloaded content),
        // not deleted-and-reinserted.
        val existing = listOf(entity(1, "u/old", "One", read = true))
        val fetched = listOf(chapter("u/new", "One"))
        val plan = buildReconcilePlan(1L, existing, fetched, matchChapters(existing, fetched))

        assertEquals(emptyList<Long>(), plan.deleteIds)
        assertEquals(emptyList<ChapterEntity>(), plan.inserts)
        assertEquals(1, plan.updates.size)
        val update = plan.updates.single()
        assertEquals(1L, update.id)
        assertEquals("u/new", update.url)
    }

    @Test
    fun reconcilePlan_vanishedChapterIsDeleted() {
        val existing = listOf(
            entity(1, "u/1", "One", read = true),
            entity(2, "u/2", "Two"),
        )
        // "Two" disappeared from the source and its name doesn't match anything.
        val fetched = listOf(chapter("u/1", "One"))
        val plan = buildReconcilePlan(1L, existing, fetched, matchChapters(existing, fetched))

        assertEquals(listOf(2L), plan.deleteIds)
        assertTrue(plan.updates.isEmpty())
        assertEquals(emptyList<ChapterEntity>(), plan.inserts)
    }

    @Test
    fun reconcilePlan_eachMetadataChangeUpdatesTheExistingRow() {
        val old = entity(7, "u/7", "Seven", read = true, readProgress = 0.6f)
        val original = chapter("u/7", "Seven")
        val changes = listOf(
            original.copy(url = "u/new"),
            original.copy(name = "New name"),
            original.copy(uploadDate = 123L),
            original.copy(chapterNumber = 7f),
            original.copy(translator = "Translator"),
            original.copy(locked = true),
        )
        for (changed in changes) {
            val fetched = listOf(changed)
            val plan = buildReconcilePlan(1L, listOf(old), fetched, matchChapters(listOf(old), fetched))
            assertEquals(listOf(7L), plan.updates.map { it.id })
            val update = plan.updates.single()
            assertEquals(changed.url, update.url)
            assertEquals(changed.name, update.name)
            assertEquals(changed.uploadDate, update.uploadDate)
            assertEquals(changed.chapterNumber, update.chapterNumber, 0f)
            assertEquals(changed.translator, update.translator)
            assertEquals(changed.locked, update.locked)
            assertTrue(plan.deleteIds.isEmpty())
            assertTrue(plan.inserts.isEmpty())
        }
    }

    @Test
    fun `keeps the stored list when the fetch is empty or truncated`() {
        // Empty is rejected even for lists too short for the truncation check.
        assertTrue(shouldKeepExistingList(existingCount = 1, fetchedCount = 0, deleteCount = 1))
        assertTrue(shouldKeepExistingList(existingCount = 40, fetchedCount = 10, deleteCount = 30))
    }

    @Test
    fun `applies the fetched list when it looks healthy`() {
        assertFalse(shouldKeepExistingList(existingCount = 0, fetchedCount = 0, deleteCount = 0))
        assertFalse(shouldKeepExistingList(existingCount = 0, fetchedCount = 5, deleteCount = 0))
        assertFalse(shouldKeepExistingList(existingCount = 19, fetchedCount = 1, deleteCount = 19))
        assertFalse(shouldKeepExistingList(existingCount = 100, fetchedCount = 105, deleteCount = 5))
    }

    @Test
    fun `suspect truncation flags deleting most of an established list`() {
        assertTrue(isSuspectTruncation(existingCount = 2000, fetchedCount = 900, deleteCount = 1100))
        assertTrue(isSuspectTruncation(existingCount = 40, fetchedCount = 19, deleteCount = 21))
    }

    @Test
    fun `suspect truncation allows small lists and modest removals`() {
        // Short catalogs restructure legitimately.
        assertFalse(isSuspectTruncation(existingCount = 19, fetchedCount = 1, deleteCount = 19))
        // Removing under half of a big list is a plausible real change.
        assertFalse(isSuspectTruncation(existingCount = 2000, fetchedCount = 1000, deleteCount = 1000))
        assertFalse(isSuspectTruncation(existingCount = 100, fetchedCount = 95, deleteCount = 5))
    }
}
