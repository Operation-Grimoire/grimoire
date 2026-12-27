package io.grimoire.reading.sync

import org.junit.Assert.*
import org.junit.Test

/**
 * Tests [ExtensionSyncReconciler] against every rule in Sections 1, 5.6, 6, 7 and
 * the end-to-end scenarios of Section 8.
 */
class ExtensionSyncReconcilerTest {
    private val hlc = Hlc(1_798_156_800_000L, 1, "dev_" + "a".repeat(26))
    private val officialAndroid = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"
    private val officialDesktop = "https://github.com/operation-grimoire/grimoire-extensions/releases/download/latest/jar-index.json"
    private val officialUpper = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/INDEX.JSON"

    private val repoXAndroid = "https://extensions.example.org/grimoire/index.json"
    private val repoXDesktop = "https://extensions.example.org/grimoire/jar-index.json"
    private val repoXId = (SyncRepoUrls.classify(repoXAndroid) as SyncRepoUrl.Eligible).repoId

    private val repoBobAndroid = "https://bob.example.org/extensions/latest/index.json"
    private val repoBobSibling = "https://bob.example.org/extensions/latest/jar-index.json"
    private val repoBobId = (SyncRepoUrls.classify(repoBobAndroid) as SyncRepoUrl.Eligible).repoId

    private val repoCustomFile = "https://custom.example.org/feeds/phone-feed.json"
    private val repoCustomFileId = (SyncRepoUrls.classify(repoCustomFile) as SyncRepoUrl.Eligible).repoId

    private val keyK = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    private fun src(
        pkg: String,
        repoId: String? = "official",
        name: String? = null,
        lang: String? = "en",
        installed: Boolean = true,
        seq: Long = 1,
    ) = SyncRecord.Source(
        sourceId = checkNotNull(SyncRepoUrls.sourceIdForPackage(pkg)),
        packageName = pkg,
        installed = installed,
        seq = seq,
        hlc = hlc,
        repoId = repoId,
        name = name,
        lang = lang,
    )

    @Test fun scenario1FirstSyncOfPhoneAndPcProducesExactOffersOnBothPlatforms() {
        val rr = src("io.grimoire.extension.en.royalroad", "official", "Royal Road", seq = 1)
        val allNovel = src("io.grimoire.extension.en.allnovel", "official", "AllNovel", seq = 2)
        val webNovel = src("io.grimoire.extension.en.webnovel", "official", "WebNovel", seq = 3)
        val ext1 = src("com.example.extension.en.ext1", repoXId, "Ext 1", seq = 4)
        val ext2 = src("com.example.extension.en.ext2", repoXId, "Ext 2", seq = 5)
        val cloudRepos = listOf(
            SyncRecord.Repo(
                repoXId, true, "Repo X",
                AndroidRepoTarget(repoXAndroid),
                DesktopRepoTarget(repoXDesktop, keyK),
                seq = 1, hlc = hlc,
            ),
        )
        val cloudSources = listOf(rr, allNovel, webNovel, ext1, ext2)

        // Phone: has Official (RR + AllNovel) and Repo X (Ext1).
        val phonePlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = cloudRepos,
            cloudSources = cloudSources,
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = true),
                ReconcilerLocalRepo(repoXAndroid, enabled = true, name = "Repo X"),
            ),
            localInstalledPackages = setOf(rr.packageName, allNovel.packageName, ext1.packageName),
        )
        assertEquals(2, phonePlan.rows.size)
        val offRow = phonePlan.rows[0] as ExtensionOfferRow.Direct
        assertTrue(offRow.isOfficial)
        assertTrue(offRow.directSingle)
        assertEquals(listOf(webNovel), offRow.extensions)

        val xRow = phonePlan.rows[1] as ExtensionOfferRow.Direct
        assertFalse(xRow.isOfficial)
        assertEquals(repoXId, xRow.repoId)
        assertTrue(xRow.directSingle)
        assertEquals(listOf(ext2), xRow.extensions)

        // PC: has Official (RR + WebNovel; catalog lacks AllNovel!) and Repo X (Ext1 + Ext2).
        val pcPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = cloudRepos,
            cloudSources = cloudSources,
            localRepos = listOf(
                ReconcilerLocalRepo(officialDesktop, enabled = true),
                ReconcilerLocalRepo(repoXDesktop, enabled = true, name = "Repo X", publicKey = keyK),
            ),
            localInstalledPackages = setOf(rr.packageName, webNovel.packageName, ext1.packageName, ext2.packageName),
            availablePackagesByRepoId = mapOf(
                "official" to setOf(rr.packageName, webNovel.packageName),
            ),
        )
        assertTrue("PC must see no offer for AllNovel", pcPlan.isEmpty)
        assertEquals(listOf(allNovel), pcPlan.unavailableExtensions)
        assertFalse("Unavailable note disappears when nothing else is offered", pcPlan.showUnavailableNote)
    }

    @Test fun scenario2UnenrolledCustomRepoOnPhoneProducesReviewRowWithSiblingOnDesktopAndZeroFetches() {
        val bobRepo = SyncRecord.Repo(
            repoBobId, true, "Bob's Repo",
            android = AndroidRepoTarget(repoBobAndroid),
            desktop = null,
            seq = 1, hlc = hlc,
        )
        val exts = (1..4).map { src("com.bob.extension.en.ext$it", repoBobId, "Bob $it", seq = it.toLong() + 1) }

        val pcPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(bobRepo),
            cloudSources = exts,
            localRepos = listOf(ReconcilerLocalRepo(officialDesktop, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        assertEquals(1, pcPlan.rows.size)
        val review = pcPlan.rows.single() as ExtensionOfferRow.Review
        assertEquals(repoBobId, review.repoId)
        assertEquals("Bob's Repo", review.displayName)
        assertEquals(repoBobSibling, review.targetUrl)
        assertEquals("https://bob.example.org/extensions/latest/", review.displayAddress)
        assertNull(review.desktopPublicKey)
        assertTrue(review.probingSibling)
        assertEquals(4, review.extensions.size)

        // Non-standard filename (not exact lowercase index.json) does NOT probe sibling on Desktop!
        val customRepo = SyncRecord.Repo(
            repoCustomFileId, true, "Custom",
            android = AndroidRepoTarget(repoCustomFile),
            desktop = null,
            seq = 10, hlc = hlc,
        )
        val noSibling = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(customRepo),
            cloudSources = listOf(src("com.custom.extension.en.a", repoCustomFileId, "A")),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
        )
        assertTrue(noSibling.isEmpty)
        assertEquals(listOf(customRepo), noSibling.unavailableRepos)
        assertFalse(noSibling.showUnavailableNote)
    }

    @Test fun scenario3SignedCustomRepoOnPcShowsKeyOnPc2AndNoAndroidSiblingProbe() {
        val aliceRepo = SyncRecord.Repo(
            repoXId, true, "Alice",
            android = null,
            desktop = DesktopRepoTarget(repoXDesktop, keyK),
            seq = 1, hlc = hlc,
        )
        val ext = src("com.alice.extension.en.story", repoXId, "Story")

        val pc2 = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(aliceRepo),
            cloudSources = listOf(ext),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
        )
        val review = pc2.rows.single() as ExtensionOfferRow.Review
        assertEquals(repoXDesktop, review.targetUrl)
        assertEquals("https://extensions.example.org/grimoire/", review.displayAddress)
        assertEquals(keyK, review.desktopPublicKey)
        assertFalse(review.probingSibling)

        // Android v1 does NOT probe index.json from desktop-only jar-index.json!
        val phone = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(aliceRepo),
            cloudSources = listOf(ext),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
        )
        assertTrue(phone.isEmpty)
        assertEquals(listOf(aliceRepo), phone.unavailableRepos)
    }

    @Test fun scenario4And5SingleExtensionShortcutAndUninstallRemovesPendingOffer() {
        val webNovel = src("io.grimoire.extension.en.webnovel", "official", "WebNovel")
        val offered = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = emptyList(),
            cloudSources = listOf(webNovel),
            localRepos = listOf(ReconcilerLocalRepo(officialAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        val direct = offered.rows.single() as ExtensionOfferRow.Direct
        assertTrue(direct.directSingle)
        assertEquals(listOf(webNovel), direct.extensions)

        // Uninstall sets installed = false -> pending offer disappears!
        val afterUninstall = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = emptyList(),
            cloudSources = listOf(webNovel.copy(installed = false, repoId = null, name = null, lang = null)),
            localRepos = listOf(ReconcilerLocalRepo(officialAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        assertTrue(afterUninstall.isEmpty)
    }

    @Test fun scenario6LocalDismissalPreventsReOfferingAndSibling404ClearsWhenDesktopSlotArrives() {
        val bobAndroidOnly = SyncRecord.Repo(repoBobId, true, "Bob", android = AndroidRepoTarget(repoBobAndroid), seq = 1, hlc = hlc)
        val bobWithDesktop = bobAndroidOnly.copy(desktop = DesktopRepoTarget(repoBobSibling, keyK), seq = 2)
        val ext = src("com.bob.extension.en.a", repoBobId, "A")
        val rr = src("io.grimoire.extension.en.royalroad", "official", "Royal Road")

        // User dismissal blocks repo even after desktop slot arrives.
        val dismissed = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(bobWithDesktop),
            cloudSources = listOf(ext),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
            dismissedRepoIds = setOf(repoBobId),
        )
        assertTrue(dismissed.isEmpty)

        // Sibling 404 cache suppresses android-only probe (and shows unavailable note while Official row exists!).
        val cached404 = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(bobAndroidOnly),
            cloudSources = listOf(rr, ext),
            localRepos = listOf(ReconcilerLocalRepo(officialDesktop, enabled = true)),
            localInstalledPackages = emptySet(),
            sibling404RepoIds = setOf(repoBobId),
        )
        assertEquals(1, cached404.rows.size) // Official only
        assertEquals(listOf(bobAndroidOnly), cached404.unavailableRepos)
        assertTrue("showUnavailableNote must be true while another offer row exists", cached404.showUnavailableNote)

        // Once repo.desktop arrives, sibling404RepoIds MUST stop suppressing it!
        val desktopArrived = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(bobWithDesktop),
            cloudSources = listOf(rr, ext),
            localRepos = listOf(ReconcilerLocalRepo(officialDesktop, enabled = true)),
            localInstalledPackages = emptySet(),
            sibling404RepoIds = setOf(repoBobId),
        )
        assertEquals(2, desktopArrived.rows.size)
        val review = desktopArrived.rows[1] as ExtensionOfferRow.Review
        assertEquals(repoBobId, review.repoId)
        assertFalse(review.probingSibling)
        assertFalse(desktopArrived.showUnavailableNote)
    }

    @Test fun scenario7HiddenLockedOrSwitchOffSuppressesEverything() {
        val rr = src("io.grimoire.extension.en.royalroad", "official", "Royal Road")
        val bob = SyncRecord.Repo(repoBobId, true, "Bob", android = AndroidRepoTarget(repoBobAndroid), seq = 1, hlc = hlc)

        // Hidden category OR PIN locked (or unknown -> fail closed): completely empty plan.
        val locked = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = true,
            cloudRepos = listOf(bob),
            cloudSources = listOf(rr),
            localRepos = listOf(ReconcilerLocalRepo(officialAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        assertTrue(locked.isEmpty)
        assertTrue(locked.unavailableRepos.isEmpty())
        assertTrue(locked.unavailableExtensions.isEmpty())
        assertFalse(locked.showUnavailableNote)

        // Local switch OFF: completely empty plan.
        val off = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = false,
            hiddenLocked = false,
            cloudRepos = listOf(bob),
            cloudSources = listOf(rr),
            localRepos = listOf(ReconcilerLocalRepo(officialAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        assertTrue(off.isEmpty)
    }

    @Test fun missingOrRemovedParentSuppressesOffersAndOfficialWinsAndSpellingsCollapse() {
        val orphanExt = src("com.orphan.extension.en.a", repoBobId, "Orphan")
        val removedRepo = SyncRecord.Repo(repoBobId, added = false, seq = 2, hlc = hlc)
        val liveRepo = SyncRecord.Repo(repoXId, added = true, name = "Repo X", android = AndroidRepoTarget(repoXAndroid), seq = 3, hlc = hlc)

        // 1. Missing parent repo OR removed parent repo (added = false) suppresses offers.
        val missingParent = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = emptyList(),
            cloudSources = listOf(orphanExt),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
        )
        assertTrue(missingParent.isEmpty)

        val removedParent = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(removedRepo),
            cloudSources = listOf(orphanExt),
            localRepos = emptyList(),
            localInstalledPackages = emptySet(),
        )
        assertTrue(removedParent.isEmpty)

        // 2. Official removed or all spellings disabled suppresses all official offers.
        val rr = src("io.grimoire.extension.en.royalroad", "official", "Royal Road")
        val officialDisabled = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = emptyList(),
            cloudSources = listOf(rr),
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = false),
                ReconcilerLocalRepo(officialUpper, enabled = false),
            ),
            localInstalledPackages = emptySet(),
        )
        assertTrue(officialDisabled.isEmpty)

        // Multiple spellings: disabled ONLY if ALL matching local rows are disabled!
        val oneSpellingEnabled = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = emptyList(),
            cloudSources = listOf(rr),
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = false),
                ReconcilerLocalRepo(officialUpper, enabled = true),
            ),
            localInstalledPackages = emptySet(),
        )
        assertEquals(1, oneSpellingEnabled.rows.size)

        // Same for custom repo multiple spellings + disabled suppresses without cloud removal.
        val extX = src("com.example.extension.en.x", repoXId, "X")
        val customAllDisabled = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(extX),
            localRepos = listOf(
                ReconcilerLocalRepo("HTTPS://EXTENSIONS.EXAMPLE.ORG:443/grimoire/index.json", enabled = false),
                ReconcilerLocalRepo(repoXAndroid, enabled = false),
            ),
            localInstalledPackages = emptySet(),
        )
        assertTrue(customAllDisabled.isEmpty)

        val customOneEnabled = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(extX),
            localRepos = listOf(
                ReconcilerLocalRepo("HTTPS://EXTENSIONS.EXAMPLE.ORG:443/grimoire/index.json", enabled = false),
                ReconcilerLocalRepo(repoXAndroid, enabled = true),
            ),
            localInstalledPackages = emptySet(),
        )
        assertEquals(1, customOneEnabled.rows.size)
        assertTrue(customOneEnabled.rows.single() is ExtensionOfferRow.Direct)

        // 3. Official before foreign (single valid cloud Source row, resolved via enabled official catalog):
        // When official repo is enabled locally and its catalog contains the package, offer under Official;
        // when official is disabled/removed, fall back to the foreign custom repo's Review/Direct offer;
        // when already installed locally, offer nothing (installed origin stays untouched).
        val foreignRR = src(rr.packageName, repoXId, "RR Foreign")
        val officialWins = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(foreignRR),
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = true),
                ReconcilerLocalRepo(repoXAndroid, enabled = true),
            ),
            localInstalledPackages = emptySet(),
            availablePackagesByRepoId = mapOf(
                SyncRepoUrls.OFFICIAL_REPO_ID to setOf(rr.packageName),
                repoXId to setOf(rr.packageName),
            ),
        )
        assertEquals(1, officialWins.rows.size)
        val offDirect = officialWins.rows.single() as ExtensionOfferRow.Direct
        assertTrue(offDirect.isOfficial)
        assertEquals(listOf(rr.packageName), offDirect.extensions.map { it.packageName })

        val officialDisabledFallback = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(foreignRR),
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = false),
            ),
            localInstalledPackages = emptySet(),
            availablePackagesByRepoId = mapOf(
                SyncRepoUrls.OFFICIAL_REPO_ID to setOf(rr.packageName),
            ),
        )
        assertEquals(1, officialDisabledFallback.rows.size)
        val foreignReview = officialDisabledFallback.rows.single() as ExtensionOfferRow.Review
        assertEquals(repoXId, foreignReview.repoId)
        assertEquals(listOf(rr.packageName), foreignReview.extensions.map { it.packageName })

        val alreadyInstalledKept = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(foreignRR),
            localRepos = listOf(ReconcilerLocalRepo(officialAndroid, enabled = true)),
            localInstalledPackages = setOf(rr.packageName),
            availablePackagesByRepoId = mapOf(SyncRepoUrls.OFFICIAL_REPO_ID to setOf(rr.packageName)),
        )
        assertTrue(
            "Already-installed extension must never be offered under official or foreign",
            alreadyInstalledKept.rows.flatMap { it.extensions }.isEmpty(),
        )
        val alreadyInstalledEnrolled = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(liveRepo),
            cloudSources = listOf(foreignRR),
            localRepos = listOf(
                ReconcilerLocalRepo(officialAndroid, enabled = true),
                ReconcilerLocalRepo(repoXAndroid, enabled = true),
            ),
            localInstalledPackages = setOf(rr.packageName),
            availablePackagesByRepoId = mapOf(SyncRepoUrls.OFFICIAL_REPO_ID to setOf(rr.packageName)),
        )
        assertTrue(alreadyInstalledEnrolled.isEmpty)
    }

    @Test fun directOffersRequireExactTargetUrlAndDesktopKeyAndHandleMissingSlotAndDismissedSources() {
        val extX = src("com.example.extension.en.x", repoXId, "X")
        val extY = src("com.example.extension.en.y", repoXId, "Y")

        // Finding 8: Cloud Android slot points at jar-index.json while local Android has index.json (same folder repoId):
        // must NOT produce a Direct offer pointing at jar-index.json; must require Review!
        val repoDifferentFile = SyncRecord.Repo(
            repoId = repoXId,
            added = true,
            name = "Repo X",
            android = AndroidRepoTarget(repoXDesktop),
            seq = 1,
            hlc = hlc,
        )
        val urlMismatchPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoDifferentFile),
            cloudSources = listOf(extX),
            localRepos = listOf(ReconcilerLocalRepo(repoXAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
        )
        assertEquals(1, urlMismatchPlan.rows.size)
        val mismatchReview = urlMismatchPlan.rows.single() as ExtensionOfferRow.Review
        assertEquals(repoXDesktop, mismatchReview.targetUrl)

        // Finding 8: Desktop local pinned key differs from cloud desktop publicKey -> must require Review, never Direct!
        val otherKey = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA="
        val repoWithCloudKey = SyncRecord.Repo(
            repoId = repoXId,
            added = true,
            name = "Repo X",
            desktop = DesktopRepoTarget(repoXDesktop, otherKey),
            seq = 2,
            hlc = hlc,
        )
        val keyMismatchPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoWithCloudKey),
            cloudSources = listOf(extX),
            localRepos = listOf(ReconcilerLocalRepo(repoXDesktop, enabled = true, publicKey = keyK)),
            localInstalledPackages = emptySet(),
        )
        assertEquals(1, keyMismatchPlan.rows.size)
        val keyReview = keyMismatchPlan.rows.single() as ExtensionOfferRow.Review
        assertEquals(otherKey, keyReview.desktopPublicKey)

        // Exact key match -> Direct using local target & local key!
        val keyMatchPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoWithCloudKey.copy(desktop = DesktopRepoTarget(repoXDesktop, keyK))),
            cloudSources = listOf(extX),
            localRepos = listOf(ReconcilerLocalRepo(repoXDesktop, enabled = true, name = "Local X", publicKey = keyK)),
            localInstalledPackages = emptySet(),
        )
        val keyDirect = keyMatchPlan.rows.single() as ExtensionOfferRow.Direct
        assertEquals(repoXDesktop, keyDirect.targetUrl)
        assertEquals(keyK, keyDirect.desktopPublicKey)
        assertEquals("Local X", keyDirect.displayName)

        // Missing Desktop slot on cloud while Desktop has enrolled local jar-index.json -> Direct with enrolled local target & key!
        val repoAndroidOnly = SyncRecord.Repo(
            repoId = repoXId,
            added = true,
            name = "Repo X",
            android = AndroidRepoTarget(repoXAndroid),
            desktop = null,
            seq = 3,
            hlc = hlc,
        )
        val missingSlotPlan = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.DESKTOP,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoAndroidOnly),
            cloudSources = listOf(extX),
            localRepos = listOf(ReconcilerLocalRepo(repoXDesktop, enabled = true, publicKey = keyK)),
            localInstalledPackages = emptySet(),
        )
        val missingSlotDirect = missingSlotPlan.rows.single() as ExtensionOfferRow.Direct
        assertEquals(repoXDesktop, missingSlotDirect.targetUrl)
        assertEquals(keyK, missingSlotDirect.desktopPublicKey)

        // Dismissed source IDs suppress only the dismissed extension while keeping siblings offered.
        val dismissedOne = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoAndroidOnly),
            cloudSources = listOf(extX, extY),
            localRepos = listOf(ReconcilerLocalRepo(repoXAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
            dismissedSourceIds = setOf(extX.sourceId),
        )
        val remainingDirect = dismissedOne.rows.single() as ExtensionOfferRow.Direct
        assertEquals(listOf(extY.packageName), remainingDirect.extensions.map { it.packageName })
        assertTrue(remainingDirect.directSingle)

        val dismissedAll = ExtensionSyncReconciler.plan(
            platform = ExtensionPlatform.ANDROID,
            extensionsEnabled = true,
            hiddenLocked = false,
            cloudRepos = listOf(repoAndroidOnly),
            cloudSources = listOf(extX, extY),
            localRepos = listOf(ReconcilerLocalRepo(repoXAndroid, enabled = true)),
            localInstalledPackages = emptySet(),
            dismissedSourceIds = setOf(extX.sourceId, extY.sourceId),
        )
        assertTrue(dismissedAll.isEmpty)
    }

    @Test fun conflictingLocalPinsRequireReviewInBothOrdersWithOrWithoutACloudSlot() {
        val android = SyncRecord.Repo(repoXId, true, "Repo", AndroidRepoTarget(repoXAndroid), null, 1, hlc)
        val source = src("org.example.reader", repoXId)
        val pinned = ReconcilerLocalRepo(repoXDesktop, true, publicKey = keyK)
        val alias = ReconcilerLocalRepo("https://EXTENSIONS.example.org:443/grimoire/jar-index.json", true)
        for (slot in listOf(null, DesktopRepoTarget(repoXDesktop, null), DesktopRepoTarget(repoXDesktop, keyK))) {
            for (locals in listOf(listOf(pinned, alias), listOf(alias, pinned), listOf(alias, pinned.copy(enabled = false)))) {
                val plan = ExtensionSyncReconciler.plan(
                    ExtensionPlatform.DESKTOP, true, false, listOf(android.copy(desktop = slot)), listOf(source), locals, emptySet(),
                )
                val review = plan.rows.single() as ExtensionOfferRow.Review
                assertEquals(repoXDesktop, review.targetUrl)
                assertTrue(review.requiresTrustResolution)
            }
        }
    }

    @Test fun nonCanonicalCloudAliasCannotHideALocalPin() {
        val slot = DesktopRepoTarget("HTTPS://EXTENSIONS.example.org:443/grimoire/jar-index.json")
        val cloud = SyncRecord.Repo(repoXId, true, desktop = slot, seq = 1, hlc = hlc)
        val plan = ExtensionSyncReconciler.plan(
            ExtensionPlatform.DESKTOP, true, false, listOf(cloud), listOf(src("org.example.reader", repoXId)),
            listOf(ReconcilerLocalRepo(repoXDesktop, publicKey = keyK)), emptySet(),
        )
        val review = plan.rows.single() as ExtensionOfferRow.Review
        assertEquals(repoXDesktop, review.targetUrl)
        assertTrue(review.requiresTrustResolution)
    }

    @Test fun consentBindsCanonicalTargetFullKeyOriginAccountAndPackagesAndFailsClosed() {
        val access = HiddenAccessState.from(false, true, true)
        val source = src("org.example.reader", repoXId)
        val cloud = SyncRecord.Repo(repoXId, true, desktop = DesktopRepoTarget(repoXDesktop, keyK), seq = 1, hlc = hlc)
        val row = ExtensionSyncReconciler.plan(
            ExtensionPlatform.DESKTOP, true, access.hideOffers, listOf(cloud), listOf(source), emptyList(), emptySet(),
        ).rows.single() as ExtensionOfferRow.Review
        val consent = ExtensionConsentSnapshot.capture("owner", 7, access, row)!!
        val packages = setOf(source.packageName)
        fun verify(
            fresh: ExtensionOfferRow? = row, account: String = "owner", generation: Long = 7,
            hidden: HiddenAccessState = access, url: String = consent.targetUrl, selected: Set<String> = packages,
        ) = consent.verify(account, generation, hidden, fresh, url, selected)
        assertTrue(verify())
        assertFalse(verify(account = "other"))
        assertFalse(verify(generation = 8))
        assertFalse(verify(fresh = null))
        assertFalse(verify(hidden = HiddenAccessState.from(false, true, false)))
        assertFalse(verify(hidden = HiddenAccessState.from(null, false, true)))
        assertFalse(verify(hidden = HiddenAccessState.from(true, false, false)))
        assertFalse(verify(url = repoXAndroid))
        assertFalse(verify(selected = setOf("org.example.changed")))
        assertFalse(verify(row.copy(targetUrl = repoXAndroid)))
        assertFalse(verify(row.copy(desktopPublicKey = null)))
        assertFalse(verify(row.copy(desktopPublicKey = "broken")))
        assertFalse(verify(row.copy(repoId = repoBobId)))
        assertFalse(verify(row.copy(extensions = emptyList())))
        assertFalse(verify(row.copy(requiresTrustResolution = true)))
        assertFalse(consent.toString().contains(repoXDesktop))
        assertEquals("6668 7aad f862 bd77 6c8f c18b 8e9f 8e20", desktopKeyFingerprint(keyK))
        assertNull(desktopKeyFingerprint("bad"))
        assertEquals("extensions.example.org", cloud.displayLabel())
        assertEquals(source.packageName, source.displayLabel())
    }

    @Test fun offerHeadersUseLocalOfficialLabelOrACustomNameAndHostAndFetchVerifiesAllPackages() {
        val source = src("org.example.reader", repoXId)
        val review = ExtensionOfferRow.Review(
            repoXId, null, repoXDesktop, SyncRepoUrls.displayAddress(repoXDesktop), keyK, false, listOf(source),
        )
        val direct = ExtensionOfferRow.Direct(repoXId, false, "  ", repoXDesktop, keyK, listOf(source), true)
        assertEquals("extensions.example.org", review.displayLabel())
        assertEquals("extensions.example.org", direct.displayLabel())
        assertEquals("Custom", review.copy(displayName = "Custom").displayLabel())
        assertEquals("Local", direct.copy(displayName = "Local").displayLabel())
        assertEquals("Built in", direct.copy(repoId = "official", isOfficial = true).displayLabel("Built in"))
        val access = HiddenAccessState.UNLOCKED
        val consent = ExtensionConsentSnapshot.capture("owner", 1, access, review)!!
        assertTrue(consent.verifyFetch("owner", 1, access, review, repoXDesktop))
        assertFalse(consent.verifyFetch("owner", 1, access, review.copy(extensions = emptyList()), repoXDesktop))
        assertFalse(consent.verifyFetch("owner", 1, access, review, repoXAndroid))
    }

    @Test fun aChecklistChoiceCannotBeSwappedForAnotherOfferedPackage() {
        val one = src("org.example.one", repoXId)
        val two = src("org.example.two", repoXId)
        val row = ExtensionOfferRow.Direct(repoXId, false, null, repoXDesktop, keyK, listOf(one, two), false)
        val access = HiddenAccessState.UNLOCKED
        val preview = ExtensionConsentSnapshot.capture("owner", 7, access, row)!!
        val choice = mutableSetOf(one.packageName)
        val approval = preview.forSelection(choice)!!
        choice.clear()
        choice.add(two.packageName)
        assertFalse(approval.verify("owner", 7, access, row, repoXDesktop, choice))
        assertTrue(approval.verify("owner", 7, access, row, repoXDesktop, setOf(one.packageName)))
        assertNull(preview.forSelection(setOf("org.example.other")))
    }

    @Test fun directOfficialConsentUsesOnlyBuiltInTargetEvenForAForeignSource() {
        val access = HiddenAccessState.from(false, false, null)
        val source = src("org.example.reader", repoXId)
        val packages = setOf(source.packageName)
        val row = ExtensionOfferRow.Direct("official", true, null, null, null, listOf(source), true)
        assertNull(ExtensionConsentSnapshot.capture("owner", 2, access, row))
        val consent = ExtensionConsentSnapshot.capture("owner", 2, access, row, officialDesktop, keyK)!!
        assertEquals("official", consent.repoId)
        assertEquals(officialDesktop, consent.targetUrl)
        assertTrue(consent.verify("owner", 2, access, row, officialDesktop, packages, officialDesktop, keyK))
        assertFalse(consent.verify("owner", 2, access, row, officialDesktop, packages, repoXDesktop, keyK))
        assertFalse(consent.verify("owner", 2, access, row, officialDesktop, packages, officialDesktop, null))
    }

    @Test fun desktopSiblingCannotBelongToAnotherParent() {
        val invalid = SyncRecord.Repo(repoXId, true, "Repo", AndroidRepoTarget(repoBobAndroid), null, 1, hlc)
        val plan = ExtensionSyncReconciler.plan(
            ExtensionPlatform.DESKTOP, true, false, listOf(invalid), listOf(src("org.example.reader", repoXId)), emptyList(), emptySet(),
        )
        assertTrue(plan.rows.isEmpty())
        assertEquals(listOf(invalid), plan.unavailableRepos)
    }
}
