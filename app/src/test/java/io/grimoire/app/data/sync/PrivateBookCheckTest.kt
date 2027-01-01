package io.grimoire.app.data.sync

import io.grimoire.app.data.library.hiddenOnReturn
import io.grimoire.app.data.local.dao.HISTORY_SHOWN
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * A private book stays hidden through removal, sign-out and retry. Exercise the real runner
 * with a service that can refuse a single move and weighs each field by its own time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateBookCheckTest {
    private val clock = TestClock()
    private val account = Account()
    private val installs = mutableListOf<LibraryInstall>()

    @After fun closeDatabases() {
        for (install in installs) install.database.close()
    }

    private inner class Account : SyncRemote {
        private val records = LinkedHashMap<RecordRef, SyncRecord>()
        private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
        private var seq = 0L

        /** Refuse only matching edits in a push. */
        var refuses: (SyncEdit) -> Boolean = { false }

        private fun later(ref: RecordRef, field: String, hlc: Hlc): Boolean {
            val old = stamps[ref to field]
            return (old == null || hlc > old).also { if (it) stamps[ref to field] = hlc }
        }

        private fun apply(edit: SyncEdit, hlc: Hlc): SyncRecord {
            val ref = edit.target
            val old = records[ref]
            if (old is SyncRecord.Deleted) return old
            val newest = listOfNotNull(old?.hlc, hlc).max()
            val record: SyncRecord = when (edit) {
                is SyncEdit.PutNovel -> {
                    val was = old as? SyncRecord.Novel
                        ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = hlc)
                    val member = edit.membership?.takeIf { it.inLibrary != was.inLibrary }
                    val category = edit.category?.takeIf { later(ref, "category", hlc) }
                    val rating = edit.rating?.takeIf { later(ref, "rating", hlc) }
                    val overrides = edit.overrides?.takeIf { later(ref, "overrides", hlc) }
                    was.copy(
                        inLibrary = member?.inLibrary ?: was.inLibrary,
                        membershipRevision = was.membershipRevision + if (member == null) 0L else 1L,
                        snapshot = edit.snapshot ?: was.snapshot,
                        overrides = overrides ?: was.overrides,
                        categoryId = if (category == null) was.categoryId else (category as? Choice.Set)?.value,
                        rating = if (rating == null) was.rating else (rating as? Choice.Set)?.value,
                        seq = ++seq, hlc = newest,
                    )
                }
                is SyncEdit.PutCategory -> {
                    val was = old as? SyncRecord.Category
                    SyncRecord.Category(
                        edit.categoryId, edit.name ?: was?.name ?: "?", edit.order ?: was?.order ?: 0,
                        edit.hidden ?: was?.hidden ?: false, ++seq, newest,
                    )
                }
                is SyncEdit.DeleteCategory -> SyncRecord.Deleted(ref, ++seq, newest)
                is SyncEdit.PutResume ->
                    SyncRecord.Resume(edit.novelId, edit.chapterId, edit.anchor, ++seq, newest, edit.chapterTitle, edit.chapterNumber)
                else -> error("Not part of these cases: $edit")
            }
            records[ref] = record
            return record
        }

        override suspend fun register(deviceId: String, device: SyncDevice) = Unit

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) = PushResponse(
            edits.map {
                when {
                    it.hlc.wallMillis > clock.now + Hlc.MAX_AHEAD_MILLIS -> EditResult.Rejected(Rejection.CLOCK_AHEAD, serverTime = clock.now)
                    refuses(it.edit) -> EditResult.Rejected(Rejection.OTHER)
                    else -> EditResult.Accepted(EditResult.Outcome.APPLIED, apply(it.edit, it.hlc))
                }
            },
            clock.now,
        )

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            val after = cursor?.substringAfterLast('.')?.toLong() ?: 0L
            return PullResponse(records.values.filter { it.seq > after }.sortedBy { it.seq }, "c1.1.$seq", true, clock.now)
        }

        fun novel() = records.values.filterIsInstance<SyncRecord.Novel>().single()

        /** Whether the website would hide the book. */
        fun hides(): Boolean {
            val id = novel().categoryId ?: return false
            return records.values.filterIsInstance<SyncRecord.Category>().any { it.categoryId == id && it.hidden }
        }
    }

    private inner class Device(private val test: TestScope, private val name: String) {
        val install = LibraryInstall(account, Random(name.hashCode().toLong()), Random(name.hashCode() + 1L), clock = clock)
            .also { installs += it }
        private val runner = SyncRunner(
            install.database, test.backgroundScope, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), { account },
            clock = clock, random = Random(name.hashCode() + 2L),
        ) { "installation of $name" }

        private fun step() {
            clock.now += 60_000
        }

        suspend fun signIn() {
            step()
            runner.start(SyncConnection(SyncSession("owner", "https://sync.test") { "token" }))
            test.runCurrent()
            check(runner.status.value is SyncStatus.Synced) { "$name: ${runner.status.value}" }
            sync()
        }

        suspend fun signOut() {
            step()
            runner.leave()
            test.runCurrent()
        }

        /** Twice: what a pull brings is weighed in the next transaction, and may have something to send. */
        fun sync() = repeat(2) {
            step()
            check(runner.syncNow())
            test.runCurrent()
            check(runner.status.value is SyncStatus.Synced) { "$name: ${runner.status.value}" }
        }

        fun category(name: String, hidden: Boolean = false): Long {
            step()
            return install.save(CategoryEntity(name = name, isHidden = hidden))
        }

        fun find(name: String): Long = checkNotNull(install.long("SELECT id FROM categories WHERE name = ?", name)) { "No $name" }

        fun addBook(category: Long? = null) {
            step()
            install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel", favorite = true, categoryId = category))
        }

        fun move(category: Long?) {
            step()
            install.exec("UPDATE novels SET categoryId = ? WHERE favorite = 1", category)
        }

        fun rate(rating: Int) {
            step()
            install.exec("UPDATE novels SET userRating = ?", rating.toLong())
        }

        fun remove() {
            step()
            install.exec("UPDATE novels SET favorite = 0")
        }

        fun add() {
            step()
            install.exec("UPDATE novels SET favorite = 1")
        }

        /** What every locked list of the app asks: is the book in a hidden category. */
        fun hides() = install.long("SELECT c.isHidden FROM novels n JOIN categories c ON c.id = n.categoryId") == 1L
        fun hasBook() = install.long("SELECT COUNT(*) FROM novels WHERE favorite = 1") == 1L

        /** The lines of History while hidden categories are locked. */
        fun lockedHistory() =
            install.long("SELECT COUNT(*) FROM reading_history h WHERE " + HISTORY_SHOWN.replace(":excludeHidden", "1"))
    }

    // ---- Changes while out of the library or offline ----

    @Test fun browseOnASignedOutPhoneKnowsTheRemovedBookWasPrivate() = runTest {
        val first = Device(this, "first")
        first.addBook(first.category("Private", hidden = true))
        first.signIn()
        first.remove()
        first.sync()
        val phone = Device(this, "phone")
        phone.signIn()
        val hidden = phone.find("Private")
        assertEquals(0L, phone.install.long("SELECT COUNT(*) FROM novels"))
        phone.signOut()
        val category = LibraryMirror.returningCategory(phone.install.database.sql, 17, "/n/1")
        assertEquals(hidden, category.hiddenId)
        phone.addBook(category.hiddenId)
        phone.signIn()
        assertTrue(phone.hides())
        assertTrue(account.hides())
    }

    @Test fun clearingBrowseDataWhileSignedOutCannotOpenAPrivateBookAtTheNextSignIn() = runTest {
        val phone = Device(this, "phone")
        val other = Device(this, "computer")
        val hidden = phone.category("Private", hidden = true)
        phone.addBook(hidden)
        phone.signIn()
        other.signIn()
        assertTrue(other.hides())
        val privateId = checkNotNull(account.novel().categoryId)
        phone.signOut()
        phone.remove()
        // Clear browse data drops this unread, undownloaded row. The saved account still has it.
        phone.install.exec("DELETE FROM novels WHERE favorite = 0")
        assertEquals(0L, phone.install.long("SELECT COUNT(*) FROM novels"))
        assertEquals(1L, phone.install.long("SELECT inLibrary FROM saved_sync_novels"))
        val cached = phone.install.database.sql.hiddenOnReturn(17, "/n/1")
        phone.install.save(NovelEntity(sourceId = 17, url = "/n/1", title = "Novel", categoryId = cached))
        assertTrue("private even before Add", phone.hides())
        phone.add()
        assertTrue(phone.hides())

        val sent = mutableListOf<SyncEdit.PutNovel>()
        account.refuses = { edit ->
            if (edit is SyncEdit.PutNovel) sent += edit
            false
        }
        phone.signIn()
        other.sync()
        assertTrue(sent.all { it.category == null || it.category == Choice.Set(privateId) })
        assertTrue(account.novel().inLibrary && account.hides())
        assertTrue(phone.hasBook() && phone.hides())
        assertTrue(other.hasBook() && other.hides())
    }

    /** One device. The book is already removed in the account when it is put back, made private and removed again. */
    @Test fun aPrivateMoveBetweenTwoRemovalsIsNotForgotten() = runTest {
        val phone = Device(this, "phone")
        phone.addBook()
        phone.signIn()
        val secret = phone.category("Private", hidden = true)
        phone.remove()
        phone.sync()
        phone.add()
        phone.move(secret)
        phone.remove()
        phone.sync()
        assertTrue(phone.hides())
        phone.add()
        assertTrue("added back, before the sync", phone.hides())
        phone.sync()
        assertTrue("added back, after the sync", phone.hides())
        assertTrue("on the website", account.hides())
    }

    /** As above, but another device adds the book back. */
    @Test fun aPrivateMoveBetweenTwoRemovalsHoldsWhenAnotherDeviceAddsTheBookBack() = runTest {
        val phone = Device(this, "phone")
        val computer = Device(this, "computer")
        phone.addBook()
        phone.signIn()
        computer.signIn()
        val secret = phone.category("Private", hidden = true)
        phone.remove()
        phone.sync()
        phone.add()
        phone.move(secret)
        phone.remove()
        phone.sync()
        computer.sync()
        computer.add()
        computer.sync()
        phone.sync()
        assertTrue(phone.hasBook())
        assertTrue("on the phone, where the reader hid it", phone.hides())
    }

    /**
     * The phone had the book in Private and removed it before its first
     * sign-in. In the account it is removed too, in no category. Its lines in History were hidden here until now.
     */
    @Test fun aFirstSignInDoesNotShowTheHistoryOfAPrivateBookOutsideTheLibrary() = runTest {
        val computer = Device(this, "computer")
        computer.addBook()
        computer.signIn()
        computer.remove()
        computer.sync()
        val phone = Device(this, "phone")
        phone.addBook(phone.category("Private", hidden = true))
        phone.install.open(1, "/c/1", clock.now)
        phone.remove()
        assertEquals(0L, phone.lockedHistory())
        phone.signIn()
        assertEquals("lines in the locked History", 0L, phone.lockedHistory())
        phone.add()
        phone.sync()
        assertTrue("added back", phone.hides())
    }

    /**
     * A move into an OPEN category was refused on the phone. Then the
     * computer hides the book.
     */
    @Test fun aRefusedOpenMoveDoesNotKeepABookInTheOpenThatAnotherDeviceHides() = runTest {
        val phone = Device(this, "phone")
        val computer = Device(this, "computer")
        phone.addBook()
        phone.signIn()
        computer.signIn()
        val open = phone.category("Open")
        account.refuses = { it is SyncEdit.PutNovel && it.category != null }
        phone.move(open)
        phone.sync()
        account.refuses = { false }
        computer.move(computer.category("Private", hidden = true))
        computer.sync()
        assertTrue(account.hides())
        phone.sync()
        assertTrue("on the phone", phone.hides())
    }

    /** The phone's clock ran ahead when the book was hidden, and was set right before it was removed. */
    @Test fun aPrivateMoveUnderAFastClockSurvivesTheRemoval() = fastClock(remove = true)

    /** Control: without the removal the move counts. */
    @Test fun aPrivateMoveUnderAFastClockCountsWithoutARemoval() = fastClock(remove = false)

    private fun fastClock(remove: Boolean) = runTest {
        val phone = Device(this, "phone")
        val open = phone.category("Open")
        val secret = phone.category("Private", hidden = true)
        phone.addBook()
        phone.signIn()
        phone.move(open)
        phone.sync()
        clock.now += 3_600_000
        phone.move(secret)
        clock.now -= 3_600_000
        if (remove) phone.remove()
        phone.sync()
        assertTrue("on the website", account.hides())
        assertTrue("on the phone", phone.hides())
    }

    /**
     * An open category whose time nobody knows, of a book the phone removed before its first sign-in. The computer
     * hides the book before the phone ever hears of it, and syncs that later.
     */
    @Test fun anUndatedOpenCategoryOfABookOutsideTheLibraryOnlyFillsAGap() = runTest {
        val phone = Device(this, "phone")
        val computer = Device(this, "computer")
        phone.addBook(phone.category("Open"))
        phone.remove()
        phone.signIn()
        computer.signIn()
        computer.addBook()
        computer.sync()
        // Offline from here.
        computer.move(computer.category("Private", hidden = true))
        phone.sync()
        computer.sync()
        phone.sync()
        assertTrue("on the website", account.hides())
        assertTrue("on the computer, where the reader hid it", computer.hides())
        assertTrue("on the phone", phone.hides())
    }

    /** A refused move into Private must survive when the book is put back and removed again before a sync. */
    @Test fun aRefusedPrivateMoveSurvivesAddingAndRemovingTheBookAgain() = runTest {
        val phone = Device(this, "phone")
        phone.addBook()
        phone.signIn()
        account.refuses = { it is SyncEdit.PutNovel && it.category != null }
        phone.move(phone.category("Private", hidden = true))
        phone.remove()
        phone.sync()
        assertTrue("after the refusal", phone.hides())
        account.refuses = { false }
        phone.add()
        phone.remove()
        phone.sync()
        phone.add()
        phone.sync()
        assertTrue("on the phone", phone.hides())
        assertTrue("on the website", account.hides())
    }

    // ---- Account choices ----

    /** A refused initial add must not be mistaken for a removal. */
    @Test fun aRefusedBookStaysInTheLibraryOfThePhone() = runTest {
        val phone = Device(this, "phone")
        phone.addBook(phone.category("Open"))
        phone.rate(8)
        phone.install.exec("UPDATE novels SET overrideTitle = 'Mine'")
        account.refuses = { it is SyncEdit.PutNovel && it.membership != null }
        phone.signIn()
        assertFalse(account.novel().inLibrary)
        assertEquals(0L, account.novel().membershipRevision)
        assertTrue("the book is in the library", phone.hasBook())
        assertEquals(8L, phone.install.long("SELECT userRating FROM novels"))
        assertEquals("Mine", phone.install.text("SELECT overrideTitle FROM novels"))
    }

    /** The removal stays local. The reader’s other changes go with the returning book. */
    @Test fun aRatingGivenBeforeARemovalWhileSignedOutIsKept() = runTest {
        val phone = Device(this, "phone")
        phone.addBook()
        phone.signIn()
        phone.signOut()
        phone.rate(9)
        phone.install.exec("UPDATE novels SET overrideTitle = 'Mine', overrideAuthor = 'Me'")
        phone.remove()
        phone.signIn()
        assertTrue(phone.hasBook())
        assertEquals(9L, phone.install.long("SELECT userRating FROM novels"))
        assertEquals("Mine", account.novel().overrides?.title)
        assertEquals("Me", account.novel().overrides?.author)
    }

    /**
     * Removed and synced, signed out, added again straight into
     * Private, signed in to the same account.
     */
    @Test fun aBookAddedBackIntoPrivateWhileSignedOutStaysPrivateAtTheSignIn() = runTest {
        val phone = Device(this, "phone")
        phone.addBook()
        phone.signIn()
        phone.remove()
        phone.sync()
        phone.signOut()
        val secret = phone.category("Private", hidden = true)
        phone.add()
        phone.move(secret)
        phone.signIn()
        assertTrue(phone.hasBook())
        assertTrue("on the phone", phone.hides())
        assertTrue("on the website", account.hides())
    }

    /** The deletion of the category was refused. */
    @Test fun aBookIsNotHeldForEverByACategoryThisDeviceDeleted() = runTest {
        val phone = Device(this, "phone")
        val computer = Device(this, "computer")
        computer.category("Fiction")
        computer.signIn()
        phone.signIn()
        account.refuses = { it is SyncEdit.DeleteCategory }
        phone.install.exec("DELETE FROM categories WHERE id = ?", phone.find("Fiction"))
        phone.sync()
        computer.addBook(computer.find("Fiction"))
        computer.sync()
        repeat(3) { phone.sync() }
        assertTrue("the book is in the library", phone.hasBook())
    }

    @Test fun aBookTakenOutOfPrivateOnPurposeStaysInTheOpen() = runTest {
        val phone = Device(this, "phone")
        val computer = Device(this, "computer")
        phone.addBook(phone.category("Private", hidden = true))
        val open = phone.category("Open")
        phone.signIn()
        computer.signIn()
        assertTrue(computer.hides())
        phone.move(open)
        phone.sync()
        computer.sync()
        for (device in listOf(phone, computer)) {
            device.signOut()
            device.signIn()
        }
        phone.sync()
        assertFalse(phone.hides() || computer.hides() || account.hides())

        // Hidden again, and taken out while signed out.
        phone.move(phone.find("Private"))
        phone.sync()
        computer.sync()
        assertTrue(computer.hides())
        phone.signOut()
        phone.move(open)
        phone.signIn()
        computer.sync()
        assertFalse(phone.hides() || computer.hides() || account.hides())
    }

    @Test fun ofThreeDevicesOneThatHidesTheBookIsEnoughInAnyOrder() {
        val orders = listOf("abc", "acb", "bac", "bca", "cab", "cba")
        for (order in orders) {
            val trial = PrivateBookCheckTest()
            try {
                trial.threeDevices(order)
            } finally {
                trial.closeDatabases()
            }
        }
    }

    private fun threeDevices(order: String) = runTest {
        val devices = order.associateWith { Device(this, "device $it") }
        devices.getValue('a').run { addBook(category("Open")) }
        devices.getValue('b').run { addBook(category("Private", hidden = true)) }
        devices.getValue('c').run { addBook() }
        for (device in devices.values) device.signIn()
        repeat(2) { for (device in devices.values) device.sync() }
        assertTrue("$order, on the website", account.hides())
        for ((name, device) in devices) assertTrue("$order, on $name", device.hides())
    }

    /** An ordinary removal sends the removal and nothing else. */
    @Test fun anOrdinaryRemovalIsOneEdit() = runTest {
        val phone = Device(this, "phone")
        phone.addBook(phone.category("Private", hidden = true))
        phone.rate(7)
        phone.signIn()
        phone.remove()
        val edit = phone.install.edits().single() as SyncEdit.PutNovel
        assertEquals(SyncEdit.PutNovel(edit.novelId, 17, "/n/1", membership = edit.membership), edit)
        assertFalse(edit.membership!!.inLibrary)
    }
}
