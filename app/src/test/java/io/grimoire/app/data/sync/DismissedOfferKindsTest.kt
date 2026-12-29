package io.grimoire.app.data.sync

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.data.preferences.ExtensionChoices
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.extension.repo.RemoteExtension
import io.grimoire.app.ui.screen.extensions.OfferPrivacy
import io.grimoire.app.ui.screen.extensions.projectOffers
import io.grimoire.reading.sync.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** Random accounts and devices: every entry of the list brings its offer back, and none is stuck outside it. */
class DismissedOfferKindsTest {
    private val stamp = Hlc(100, 0, "dev_" + "a".repeat(26))
    private val packages = (0..5).map { "io.grimoire.extension.en.p$it" }
    private val official = ExtensionRepository.DEFAULT_REPO_INDEX_URL
    private val urls = (0..2).map { "https://r$it.example.org/a/index.json" }
    private fun idOf(url: String) = (SyncRepoUrls.classify(url) as SyncRepoUrl.Eligible).repoId
    private fun listing(pkg: String) =
        RemoteExtension("L$pkg", pkg, "en", "https://x.example.org", 1, "1", "a.apk", "https://x.example.org/$pkg.apk")

    @Test fun eachDismissedItemHasTheRightKindAndBringsBackItsOffer() {
        val engine = LibraryInstall(StandInRemote(), Random(1), Random(2)).engine
        val owner = ExtensionOwner("owner")
        var listedOnce = 0
        var stuckChecks = 0
        repeat(500) { seed ->
            val random = Random(seed.toLong())
            val repos = urls.map { SyncRecord.Repo(idOf(it), random.nextInt(5) > 0, "R", AndroidRepoTarget(
                if (random.nextInt(6) == 0) it.replace("index.json", "other.json") else it), seq = 1, hlc = stamp) }
            val parents = urls.map(::idOf) + SyncRepoUrls.OFFICIAL_REPO_ID
            val sources = packages.map {
                SyncRecord.Source(SyncRepoUrls.sourceIdForPackage(it)!!, it, random.nextInt(6) > 0, 2, stamp, parents[random.nextInt(4)], name = "N$it")
            }
            val local = (urls + official).filter { random.nextBoolean() }
                .mapIndexed { index, it -> RepoEntity(index + 1L, "R", it, enabled = random.nextInt(4) > 0) }
            val catalogs = local.associate { row -> row.indexUrl to
                if (random.nextInt(6) == 0) null else packages.filter { random.nextInt(4) > 0 }.map(::listing) }
            val installed = packages.filter { random.nextInt(6) == 0 }.toSet()
            val tokens = parents.dropLast(1) + sources.map { it.sourceId }
            val dismissed = tokens.filter { random.nextBoolean() }.toSet()
            val removed = dismissed.filter { random.nextInt(4) == 0 }.toSet()

            fun project(turnedDown: Set<String>) = projectOffers(
                ExtensionSessionState(owner, ExtensionChoices(true, true, turnedDown + removed, turnedDown), ExtensionCloud(repos, sources), engine) {},
                local, installed, OfferPrivacy("owner", false), emptyMap(),
            ) { catalogs[it] }
            fun shown(turnedDown: Set<String>) = project(turnedDown).visibleOffers(OfferPrivacy("owner", false))
                .flatMap { offer -> listOf(offer.binding!!.row.repoId) + offer.binding!!.row.extensions.map { it.sourceId } }.toSet()

            var rest = dismissed - removed
            while (true) {
                val list = project(rest).dismissed
                assertEquals("seed $seed", list.size, list.map { it.token }.toSet().size)
                assertTrue("seed $seed", rest.containsAll(list.map { it.token }))
                if (list.isEmpty()) break
                listedOnce++
                for (entry in list) {
                    assertEquals("seed $seed", entry.token in parents, entry.lang == null)
                    assertTrue("seed $seed: ${entry.token} brings nothing", entry.token in shown(rest - entry.token))
                }
                rest = rest - list[random.nextInt(list.size)].token
            }
            // Nothing left in the list: then nothing more can be had by forgetting all the others either.
            assertEquals("seed $seed", shown(emptySet()), shown(rest))
            if (rest.isNotEmpty()) stuckChecks++
        }
        assertTrue(listedOnce > 10 && stuckChecks > 10)
    }
}
