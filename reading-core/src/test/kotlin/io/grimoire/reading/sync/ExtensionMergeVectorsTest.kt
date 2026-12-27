package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Shared repository merge cases M1–M15, including switching off after a successful sync.
 */
class ExtensionMergeVectorsTest {
    private val deviceA = "dev_" + "a".repeat(26)
    private val deviceB = "dev_" + "b".repeat(26)
    private val repoUrlA = "https://github.com/alice/my-exts/releases/download/latest/index.json"
    private val repoUrlD = "https://github.com/alice/my-exts/releases/download/latest/jar-index.json"
    private val repoId = (SyncRepoUrls.classify(repoUrlA) as SyncRepoUrl.Eligible).repoId
    private val targetA = AndroidRepoTarget(repoUrlA)
    private val keyK = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val targetDK = DesktopRepoTarget(repoUrlD, keyK)
    private val targetDUnsigned = DesktopRepoTarget(repoUrlD, null)

    private val pkg = "io.grimoire.extension.en.royalroad"
    private val sourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkg))

    private fun hlc(t: Long, dev: String = deviceA) = Hlc(t * 1_000L, 0, dev)

    private suspend fun FakeSyncService.setup(now: Long = 100_000L): FakeSyncService {
        features = SyncFeatures(extensions = true)
        remote.register(deviceA, SyncDevice(SyncDevice.Platform.ANDROID, "1.0"))
        return this
    }

    private suspend fun FakeSyncService.send(token: String, edit: SyncEdit, stamp: Hlc): EditResult =
        remote.push(deviceA, token, listOf(StampedEdit(edit, stamp))).results.single()

    @Test fun m1RepoAddRemoveAddConvergesInBothArrivalOrders() = runBlocking {
        // M1: Add_D(5, "N1", K), Remove(10), Add_A(12, "N2", A) in orders (5,10,12) and (5,12,10).
        val addD = SyncEdit.PutRepo(repoId, added = true, name = "N1", desktop = targetDK, onlyIfMissing = false) to hlc(5)
        val remove = SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false) to hlc(10)
        val addA = SyncEdit.PutRepo(repoId, added = true, name = "N2", android = targetA, onlyIfMissing = false) to hlc(12)

        for (order in listOf(listOf(addD, remove, addA), listOf(addD, addA, remove))) {
            val svc = FakeSyncService { 100_000L }.setup()
            order.forEachIndexed { i, (edit, stamp) -> svc.send("t$i", edit, stamp) }
            val stored = checkNotNull(svc.storedRepo(repoId))
            assertTrue(stored.added)
            assertEquals(targetA, stored.android)
            assertEquals(hlc(12), stored.androidHlc)
            assertNull(stored.desktop)
            assertNull(stored.desktopHlc)
            assertEquals("N2", stored.name)
            assertEquals(hlc(12), stored.nameHlc)
            assertEquals(hlc(10), stored.removedHlc)
            assertEquals(hlc(12), stored.hlc)
        }
    }

    @Test fun m2RepoDoubleRemoveConvergesAndDeletedAtPreservesUninterruptedInactivePeriod() = runBlocking {
        // M2: Add_A(5, "N1", A), Remove(10), Add_A(20, "N2", A), Remove(30).
        // Payload + clocks identical in (5,10,30,20) and (5,10,20,30); deletedAt differs by transition sequence!
        var wall = 100_000L
        val add5 = SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false) to hlc(5)
        val rem10 = SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false) to hlc(10)
        val add20 = SyncEdit.PutRepo(repoId, added = true, name = "N2", android = targetA, onlyIfMissing = false) to hlc(20)
        val rem30 = SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false) to hlc(30)

        // Sequence 1: 5, 10 (t=100000), 30 (t=200000), 20 (t=300000) -> uninterrupted inactive since removal 10!
        val svc1 = FakeSyncService { wall }.setup()
        svc1.send("a", add5.first, add5.second)
        wall = 110_000L
        svc1.send("b", rem10.first, rem10.second)
        wall = 200_000L
        svc1.send("c", rem30.first, rem30.second)
        wall = 300_000L
        val res20 = svc1.send("d", add20.first, add20.second)
        assertEquals(EditResult.Outcome.SUPERSEDED, (res20 as EditResult.Accepted).outcome)
        val s1 = checkNotNull(svc1.storedRepo(repoId))
        assertFalse(s1.added)
        assertNull(s1.android)
        assertNull(s1.desktop)
        assertNull(s1.name)
        assertEquals(hlc(30), s1.removedHlc)
        assertEquals(hlc(30), s1.hlc)
        assertEquals(110_000L, s1.deletedAt)

        // Sequence 2: 5, 10 (t=110000), 20 (t=150000, re-added!), 30 (t=250000) -> deletedAt is time of removal 30!
        wall = 100_000L
        val svc2 = FakeSyncService { wall }.setup()
        svc2.send("a", add5.first, add5.second)
        wall = 110_000L
        svc2.send("b", rem10.first, rem10.second)
        wall = 150_000L
        svc2.send("c", add20.first, add20.second)
        assertNull(svc2.storedRepo(repoId)!!.deletedAt)
        wall = 250_000L
        svc2.send("d", rem30.first, rem30.second)
        val s2 = checkNotNull(svc2.storedRepo(repoId))
        assertFalse(s2.added)
        assertNull(s2.android)
        assertNull(s2.desktop)
        assertNull(s2.name)
        assertEquals(hlc(30), s2.removedHlc)
        assertEquals(hlc(30), s2.hlc)
        assertEquals(250_000L, s2.deletedAt)
        // Stripped wire form has no name/android/desktop.
        assertEquals(SyncRecord.Repo(repoId, false, null, null, null, s2.seq, hlc(30)), s2.toRecord())
    }

    @Test fun m3RepoIndependentAndroidAndDesktopMergeInBothOrders() = runBlocking {
        // M3: Add_A(5, "Phone", A), Add_D(12, "PC", K) in both orders (5,12) and (12,5).
        val addA = SyncEdit.PutRepo(repoId, added = true, name = "Phone", android = targetA, onlyIfMissing = false) to hlc(5)
        val addD = SyncEdit.PutRepo(repoId, added = true, name = "PC", desktop = targetDK, onlyIfMissing = false) to hlc(12)
        for (order in listOf(listOf(addA, addD), listOf(addD, addA))) {
            val svc = FakeSyncService { 100_000L }.setup()
            order.forEachIndexed { i, (edit, stamp) -> svc.send("t$i", edit, stamp) }
            val stored = checkNotNull(svc.storedRepo(repoId))
            assertTrue(stored.added)
            assertEquals(targetA, stored.android)
            assertEquals(hlc(5), stored.androidHlc)
            assertEquals(targetDK, stored.desktop)
            assertEquals(hlc(12), stored.desktopHlc)
            assertEquals("PC", stored.name)
            assertEquals(hlc(12), stored.nameHlc)
            assertEquals(hlc(12), stored.hlc)
        }
    }

    @Test fun m4RepoOnlyIfMissingFillInheritsLivePlatformStampAndSecondFillIsAlreadyApplied() = runBlocking {
        // M4: Add_A(5, "N1", A) -> Fill_D(15, K, onlyIfMissing=true) -> Fill_D(20, unsigned, onlyIfMissing=true).
        val svc = FakeSyncService { 100_000L }.setup()
        val r1 = svc.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        assertEquals(EditResult.Outcome.APPLIED, (r1 as EditResult.Accepted).outcome)
        val seqAfter1 = r1.record.seq

        val r2 = svc.send("t2", SyncEdit.PutRepo(repoId, added = true, desktop = targetDK, onlyIfMissing = true), hlc(15))
        assertEquals(EditResult.Outcome.APPLIED, (r2 as EditResult.Accepted).outcome)
        assertTrue("seq must advance on M4 fill even though hlc stays 5", r2.record.seq > seqAfter1)
        assertEquals(hlc(5), r2.record.hlc)
        val stored2 = checkNotNull(svc.storedRepo(repoId))
        assertEquals(targetDK, stored2.desktop)
        assertEquals(hlc(5), stored2.desktopHlc)

        val r3 = svc.send("t3", SyncEdit.PutRepo(repoId, added = true, desktop = targetDUnsigned, onlyIfMissing = true), hlc(20))
        assertEquals(EditResult.Outcome.ALREADY_APPLIED, (r3 as EditResult.Accepted).outcome)
        assertEquals(targetDK, (r3.record as SyncRecord.Repo).desktop)
        assertEquals(r2.record.seq, r3.record.seq)
    }

    @Test fun m5RepoOnlyIfMissingFillOnRemovedRepoReturnsAlreadyApplied() = runBlocking {
        // M5: Add_A(5, "N1", A) -> Remove(10) -> Fill_D(15, K, onlyIfMissing=true).
        val svc = FakeSyncService { 100_000L }.setup()
        svc.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        svc.send("t2", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10))
        val r3 = svc.send("t3", SyncEdit.PutRepo(repoId, added = true, desktop = targetDK, onlyIfMissing = true), hlc(15))
        assertEquals(EditResult.Outcome.ALREADY_APPLIED, (r3 as EditResult.Accepted).outcome)
        val stored = checkNotNull(svc.storedRepo(repoId))
        assertFalse(stored.added)
        assertNull(stored.desktop)
        assertEquals(hlc(10), stored.removedHlc)
        assertEquals(hlc(10), stored.hlc)
    }

    @Test fun m6RepoRemoveOnEmptyDbReturnsNotFoundAndCreatesNothing() = runBlocking {
        // M6: Empty DB -> Remove(10) -> Rejected(id_mismatch, detail="not_found"), nothing created.
        val svc = FakeSyncService { 100_000L }.setup()
        val r = svc.send("t1", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10))
        assertEquals(EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.NOT_FOUND), r)
        assertNull(svc.storedRepo(repoId))
        assertNull(svc.record(RecordRef(RecordKind.REPO, repoId)))
    }

    @Test fun m7RepoReAddedThenFillInheritsNewPlatformStamp() = runBlocking {
        // M7: Add_A(5, "N1", A) -> Remove(10) -> Add_A(20, "N2", A) -> Fill_D(25, K, onlyIfMissing=true).
        val svc = FakeSyncService { 100_000L }.setup()
        svc.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        svc.send("t2", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10))
        svc.send("t3", SyncEdit.PutRepo(repoId, added = true, name = "N2", android = targetA, onlyIfMissing = false), hlc(20))
        val r4 = svc.send("t4", SyncEdit.PutRepo(repoId, added = true, desktop = targetDK, onlyIfMissing = true), hlc(25))
        assertEquals(EditResult.Outcome.APPLIED, (r4 as EditResult.Accepted).outcome)
        val stored = checkNotNull(svc.storedRepo(repoId))
        assertTrue(stored.added)
        assertEquals(targetA, stored.android)
        assertEquals(hlc(20), stored.androidHlc)
        assertEquals(targetDK, stored.desktop)
        assertEquals(hlc(20), stored.desktopHlc)
        assertEquals("N2", stored.name)
        assertEquals(hlc(20), stored.nameHlc)
        assertEquals(hlc(10), stored.removedHlc)
        assertEquals(hlc(20), stored.hlc)
    }

    @Test fun m8SourceInstallUninstallInstallConvergesInAllOrdersAfterRowExists() = runBlocking {
        // M8: Install(1, official, "A", "en"), Uninstall(2), Install(3, official, "B", None).
        val i1 = SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", name = "A", lang = "en", onlyIfMissing = false) to hlc(1)
        val u2 = SyncEdit.PutSource(sourceId, pkg, installed = false, onlyIfMissing = false) to hlc(2)
        val i3 = SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", name = "B", lang = null, onlyIfMissing = false) to hlc(3)

        val orders = listOf(
            listOf(i1, u2, i3),
            listOf(i1, i3, u2),
            listOf(i3, i1, u2),
            listOf(i3, u2, i1),
        )
        for (order in orders) {
            val svc = FakeSyncService { 100_000L }.setup()
            order.forEachIndexed { idx, (edit, stamp) -> svc.send("t$idx", edit, stamp) }
            val rec = svc.record(RecordRef(RecordKind.SOURCE, sourceId)) as SyncRecord.Source
            assertTrue(rec.installed)
            assertEquals("official", rec.repoId)
            assertEquals("B", rec.name)
            assertNull(rec.lang)
            assertEquals(hlc(3), rec.hlc)
        }
    }

    @Test fun m9SourceInstallInstallUninstallStripsMetadataInAllOrdersAfterRowExists() = runBlocking {
        // M9: Install(1, official, "A", "en"), Install(2, official, "B", "en"), Uninstall(5).
        val i1 = SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", name = "A", lang = "en", onlyIfMissing = false) to hlc(1)
        val i2 = SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", name = "B", lang = "en", onlyIfMissing = false) to hlc(2)
        val u5 = SyncEdit.PutSource(sourceId, pkg, installed = false, onlyIfMissing = false) to hlc(5)

        for (order in listOf(listOf(i1, i2, u5), listOf(i1, u5, i2), listOf(i2, u5, i1), listOf(i2, i1, u5))) {
            val svc = FakeSyncService { 100_000L }.setup()
            order.forEachIndexed { idx, (edit, stamp) -> svc.send("t$idx", edit, stamp) }
            val rec = svc.record(RecordRef(RecordKind.SOURCE, sourceId)) as SyncRecord.Source
            assertFalse(rec.installed)
            assertNull(rec.repoId)
            assertNull(rec.name)
            assertNull(rec.lang)
            assertEquals(hlc(5), rec.hlc)
        }
    }

    @Test fun m10SourceOnlyIfMissingOnUninstalledSourceReturnsAlreadyApplied() = runBlocking {
        // M10: Install(1) -> Uninstall(5) -> Install(10, onlyIfMissing=true).
        val svc = FakeSyncService { 100_000L }.setup()
        svc.send("t1", SyncEdit.PutSource(sourceId, pkg, true, "official", "A", "en", onlyIfMissing = false), hlc(1))
        svc.send("t2", SyncEdit.PutSource(sourceId, pkg, false, onlyIfMissing = false), hlc(5))
        val r3 = svc.send("t3", SyncEdit.PutSource(sourceId, pkg, true, "official", "A", "en", onlyIfMissing = true), hlc(10))
        assertEquals(EditResult.Outcome.ALREADY_APPLIED, (r3 as EditResult.Accepted).outcome)
        val rec = r3.record as SyncRecord.Source
        assertFalse(rec.installed)
        assertNull(rec.repoId)
        assertEquals(hlc(5), rec.hlc)
    }

    @Test fun m11SourceUninstallOnEmptyDbReturnsNotFoundAndCreatesNothing() = runBlocking {
        // M11: Empty DB -> Uninstall(10) -> Rejected(id_mismatch, detail="not_found"), nothing created.
        val svc = FakeSyncService { 100_000L }.setup()
        val r = svc.send("t1", SyncEdit.PutSource(sourceId, pkg, installed = false, onlyIfMissing = false), hlc(10))
        assertEquals(EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.NOT_FOUND), r)
        assertNull(svc.storedSource(sourceId))
        assertNull(svc.record(RecordRef(RecordKind.SOURCE, sourceId)))
    }

    @Test fun m12SourceInstallWithoutRepoIdIsRejected() = runBlocking {
        // M12: extensions ON: Install(1, repoId=None, "A") -> Rejected(id_mismatch).
        val svc = FakeSyncService { 100_000L }.setup()
        val r = svc.send("t1", SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = null, name = "A", onlyIfMissing = false), hlc(1))
        assertEquals(EditResult.Rejected(Rejection.ID_MISMATCH), r)
    }

    @Test fun m13RepoNameOnlyMutationIsAlwaysRejectedRegardlessOfState() = runBlocking {
        // M13: Any PutRepo carrying name without android or desktop (normal or onlyIfMissing, empty/live/removed).
        val svc = FakeSyncService { 100_000L }.setup()
        // Absent repo:
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH),
            svc.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "Only", onlyIfMissing = false), hlc(1)),
        )
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH),
            svc.send("t2", SyncEdit.PutRepo(repoId, added = true, name = "Only", onlyIfMissing = true), hlc(2)),
        )
        // Live repo:
        svc.send("t3", SyncEdit.PutRepo(repoId, added = true, name = "Live", android = targetA, onlyIfMissing = false), hlc(5))
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH),
            svc.send("t4", SyncEdit.PutRepo(repoId, added = true, name = "Renamed", onlyIfMissing = false), hlc(6)),
        )
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH),
            svc.send("t5", SyncEdit.PutRepo(repoId, added = null, name = "Renamed", onlyIfMissing = true), hlc(7)),
        )
        // Removed repo:
        svc.send("t6", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10))
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH),
            svc.send("t7", SyncEdit.PutRepo(repoId, added = true, name = "Ghost", onlyIfMissing = false), hlc(12)),
        )
    }

    @Test fun m14RepoLiveRestoreSetsCutoffSupersedingDelayedEditsInBothOrders() = runBlocking {
        // M14: Starting live at 5: Add_D(20, "PC", K) and live Restore(30, A+"Restored") in both orders.
        // Order 1: live@5 -> Add_D(20) -> Restore(30).
        val svc1 = FakeSyncService { 100_000L }.setup()
        svc1.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        svc1.send("t2", SyncEdit.PutRepo(repoId, added = true, name = "PC", desktop = targetDK, onlyIfMissing = false), hlc(20))
        svc1.restoreRepo(repoId, restoreHlc = hlc(30, deviceB), added = true, name = "Restored", android = targetA)

        // Order 2: live@5 -> Restore(30) -> delayed Add_D(20) (superseded by cutoff 30!).
        val svc2 = FakeSyncService { 100_000L }.setup()
        svc2.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        svc2.restoreRepo(repoId, restoreHlc = hlc(30, deviceB), added = true, name = "Restored", android = targetA)
        val delayed = svc2.send("t2", SyncEdit.PutRepo(repoId, added = true, name = "PC", desktop = targetDK, onlyIfMissing = false), hlc(20))
        assertEquals(EditResult.Outcome.SUPERSEDED, (delayed as EditResult.Accepted).outcome)
        // Also an automatic fill at <= 30 returns AlreadyApplied.
        val fill = svc2.send("t3", SyncEdit.PutRepo(repoId, added = true, desktop = targetDK, onlyIfMissing = true), hlc(25))
        assertEquals(EditResult.Outcome.ALREADY_APPLIED, (fill as EditResult.Accepted).outcome)

        for (svc in listOf(svc1, svc2)) {
            val stored = checkNotNull(svc.storedRepo(repoId))
            assertTrue(stored.added)
            assertEquals(targetA, stored.android)
            assertEquals(hlc(30, deviceB), stored.androidHlc)
            assertNull(stored.desktop)
            assertEquals("Restored", stored.name)
            assertEquals(hlc(30, deviceB), stored.nameHlc)
            assertEquals(hlc(30, deviceB), stored.removedHlc)
            assertEquals(hlc(30, deviceB), stored.hlc)
        }
    }

    @Test fun m15RepoFillInheritedStampClearedByLaterRemovalMatchingM5() = runBlocking {
        // M15 (reverse of M5): Add_A(5, "N1", A) -> Fill_D(15, K, onlyIfMissing=true) -> Remove(10).
        val svc = FakeSyncService { 100_000L }.setup()
        svc.send("t1", SyncEdit.PutRepo(repoId, added = true, name = "N1", android = targetA, onlyIfMissing = false), hlc(5))
        val fill = svc.send("t2", SyncEdit.PutRepo(repoId, added = true, desktop = targetDK, onlyIfMissing = true), hlc(15))
        assertEquals(EditResult.Outcome.APPLIED, (fill as EditResult.Accepted).outcome)
        assertEquals(hlc(5), svc.storedRepo(repoId)!!.desktopHlc)

        val rem = svc.send("t3", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10))
        assertEquals(EditResult.Outcome.APPLIED, (rem as EditResult.Accepted).outcome)
        val stored = checkNotNull(svc.storedRepo(repoId))
        assertFalse(stored.added)
        assertNull(stored.android)
        assertNull(stored.desktop)
        assertNull(stored.name)
        assertEquals(hlc(10), stored.removedHlc)
        assertEquals(hlc(10), stored.hlc)
    }

    @Test fun switchOffAfterOnStopsAllExtensionWritesWhileReadsContinueAndFeaturesStayFresh() = runBlocking {
        val svc = FakeSyncService { 100_000L }.setup()
        val add = SyncEdit.PutRepo(repoId, added = true, name = "Alice", android = targetA, onlyIfMissing = false)
        val firstPush = svc.remote.push(deviceA, "tok-1", listOf(StampedEdit(add, hlc(5))))
        assertTrue(firstPush.features.extensions)
        assertEquals(EditResult.Outcome.APPLIED, (firstPush.results.single() as EditResult.Accepted).outcome)

        // Turn extensions OFF after ON.
        svc.features = SyncFeatures(extensions = false)

        // Replay of tok-1 returns fresh features (extensions = false), NOT stale features!
        val replay = svc.remote.push(deviceA, "tok-1", listOf(StampedEdit(add, hlc(5))))
        assertFalse(replay.features.extensions)

        // Every new PutRepo and PutSource (install or uninstall) returns extensions_disabled.
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.EXTENSIONS_DISABLED),
            svc.send("tok-2", SyncEdit.PutRepo(repoId, added = false, onlyIfMissing = false), hlc(10)),
        )
        assertEquals(
            EditResult.Rejected(Rejection.ID_MISMATCH, detail = ExtensionRefusalCodes.EXTENSIONS_DISABLED),
            svc.send("tok-3", SyncEdit.PutSource(sourceId, pkg, installed = true, repoId = "official", onlyIfMissing = false), hlc(11)),
        )

        // Existing repo record still arrives in pulls!
        val pulled = svc.remote.pull(deviceA, null, 200)
        assertFalse(pulled.features.extensions)
        assertEquals(listOf(repoId), pulled.changes.filterIsInstance<SyncRecord.Repo>().map { it.repoId })
    }
}
