package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/**
 * A one-slot repo and an official source both reduce to an independent last-writer register.
 * Apply the reader intents in delivery order, without looking at the engine's chosen batches.
 */
class ExtensionOrderTest {
    private data class Value(val present: Boolean, val name: String?, val stamp: Hlc)
    private class Crash : RuntimeException()

    private class Account(val id: Int, val remote: FakeSyncService) {
        val model = mutableMapOf<RecordRef, Value>()
        val tokens = mutableMapOf<String, FakeSyncService.Push>()

        fun deliver(target: RecordRef, next: Value) {
            val previous = model[target]
            if (previous == null && !next.present) return
            if (previous != null && previous.stamp >= next.stamp) return
            val count = model.count { it.key.kind == target.kind && it.value.present }
            val cap = if (target.kind == RecordKind.REPO) remote.maxRepos else remote.maxSources
            if (next.present && previous?.present != true && count >= cap) return
            model[target] = next
        }

        fun verify(context: String) {
            val observed = remote.live().mapValues { (_, record) ->
                when (record) {
                    is SyncRecord.Repo -> Value(record.added, record.name, record.hlc)
                    is SyncRecord.Source -> Value(record.installed, record.name, record.hlc)
                    else -> error("Unexpected library record")
                }
            }
            assertEquals(context, model, observed)
            for (push in remote.pushes) {
                val prior = tokens.putIfAbsent(push.token, push)
                if (prior != null) assertEquals(context, prior, push)
            }
        }
    }

    private class Device(var account: Account, val clock: SyncClock, val random: Random) {
        val db = SqliteSyncStore()
        var enabled = true
        var pending: Pair<RecordRef, Value>? = null
        var cut = 0
        var engine = reopen()

        fun reopen(): SyncEngine {
            val store = SqliteSyncStore(db.database)
            val crashable = object : SyncStore by store {
                override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
                    val result = store.transaction(block)
                    if (cut > 0 && --cut == 0) throw Crash()
                    return result
                }
            }
            return SyncEngine("user-${account.id}", SyncDevice(SyncDevice.Platform.ANDROID, "1"),
                crashable, account.remote.remote, clock, random, extensionsEnabled = { enabled })
        }

        suspend fun action(repo: Boolean, key: Int, present: Boolean, label: String) {
            val url = "https://r$key.example.org/index.json"
            val pkg = "org.example.reader$key"
            val official = "https://github.com/Operation-Grimoire/grimoire-extensions/releases/download/latest/index.json"
            val queued = when {
                repo && present -> engine.queueRepoAdd(url, ExtensionPlatform.ANDROID, label)
                repo -> engine.queueRepoRemove(url)
                present -> engine.queueSourceInstall(pkg, official, label)
                else -> engine.queueSourceUninstall(pkg)
            }
            if (enabled) {
                assertNotNull(queued)
                pending = queued!!.edit.target to Value(present, label.takeIf { present }, queued.hlc)
            } else assertNull(queued)
        }

        suspend fun toggle() {
            enabled = !enabled
            engine.onExtensionsSwitchChanged(enabled)
            pending = null
        }

        suspend fun switchAccount(next: Account) {
            engine.invalidateExtensionSession()
            db.clear()
            pending = null
            account = next
            enabled = true
            engine = reopen()
            engine.sync()
        }

        suspend fun damage() {
            db.database.transaction { it.execute("UPDATE sync_extension_outbox SET edit = '{' WHERE batch IS NULL") }
            pending = null
        }

        suspend fun deliver(context: String) {
            val start = account.remote.pushes.size
            cut = 1 + random.nextInt(20)
            account.remote.loseNextPushAnswer = random.nextBoolean() && pending != null
            try {
                engine.sync()
            } catch (_: Crash) {
                // Some commits have already taken effect, possibly including a frozen token.
            }
            cut = 0
            engine = reopen()
            if (random.nextBoolean()) engine.fetch()
            engine.sync()
            val sent = account.remote.pushes.drop(start).flatMap { it.edits }
            val expected = pending
            if (expected == null) assertTrue(context, sent.isEmpty())
            else {
                assertTrue(context, sent.isNotEmpty())
                for (edit in sent) {
                    assertEquals(context, expected.first, edit.edit.target)
                    assertEquals(context, expected.second.stamp, edit.hlc)
                }
                account.deliver(expected.first, expected.second)
            }
            pending = null
            account.verify(context)
        }
    }

    @Test fun threeDevicesTwoAccounts() = runBlocking {
        val seeds = System.getenv("GRIMOIRE_EXTENSION_TEST_SEEDS")?.toIntOrNull()?.let { 0 until it } ?: listOf(7, 19, 61, 223)
        for (seed in seeds) {
            val random = Random(seed.toLong())
            var now = 1_700_000_000_000L
            val accounts = List(2) { Account(it, FakeSyncService { now }.apply {
                features = SyncFeatures(extensions = true, pushCursor = true)
            }) }
            val devices = List(3) { Device(accounts[it % 2], SyncClock.wallOnly { now }, random) }
            for (device in devices) device.engine.sync()
            repeat(12) { round ->
                val context = "seed $seed round $round"
                for (account in accounts) {
                    account.remote.maxRepos = random.nextInt(4)
                    account.remote.maxSources = random.nextInt(4)
                }
                for (device in devices.shuffled(random)) {
                    now += 10_000
                    device.action(random.nextBoolean(), random.nextInt(3), random.nextInt(3) != 0, "device-$now")
                    when (random.nextInt(8)) {
                        0 -> device.switchAccount(accounts[1 - device.account.id])
                        1 -> device.toggle()
                        2 -> device.damage()
                        3 -> device.engine = device.reopen()
                    }
                }
                for (device in devices.shuffled(random)) {
                    now += 10_000
                    device.deliver(context)
                    now += 10_000
                    device.engine.sync()
                    assertTrue(context, device.db.outbox.isEmpty())
                }
                for (device in devices) {
                    device.engine.fetch()
                    assertEquals(context, device.account.remote.live(), device.db.records)
                }
            }
        }
    }
}
