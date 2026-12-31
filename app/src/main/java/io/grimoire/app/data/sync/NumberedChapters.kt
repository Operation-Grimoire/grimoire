package io.grimoire.app.data.sync

import io.grimoire.reading.epub.EpubNumbers
import io.grimoire.reading.epub.NumberingApp
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncSql

/** What the old chapter numbers of the source EPUB in row [novel] mean, or null while its chapters still have them. */
internal fun savedNumbers(sql: SyncSql, novel: Long): EpubNumbers? =
    sql.query("SELECT numbers FROM epub_numbers WHERE novelId = ?", listOf(novel)) { it.text(0)!! }.firstOrNull()?.let(EpubNumbers::decode)

internal fun keepNumbers(sql: SyncSql, novel: Long, numbers: EpubNumbers) =
    sql.execute("INSERT OR REPLACE INTO epub_numbers (novelId, numbers) VALUES (?, ?)", listOf(novel, numbers.encode()))

/** Which app each device of the account has. The two apps numbered the chapters of an EPUB differently. */
internal class NumberWriters(private val sql: SyncSql) {
    private fun has(table: String) = sql.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(table)) { true }.isNotEmpty()
    private val own by lazy { if (!has("sync_state")) null else sql.query("SELECT deviceId FROM sync_state") { it.text(0) }.firstOrNull() }
    private val others by lazy {
        if (!has(TABLE)) emptyMap() else sql.query("SELECT deviceId, app FROM $TABLE") { it.text(0)!! to it.text(1) }.toMap()
    }

    /** The app of the device, or null when nobody has said it here. */
    fun of(deviceId: String): NumberingApp? =
        if (deviceId.isEmpty() || deviceId == own) NumberingApp.PHONE else others[deviceId]?.let { name -> NumberingApp.entries.firstOrNull { it.name == name } }

    /** Has the account asked for the app of the device after this sync, unless that was done before. Whether the answer is still to come. */
    fun ask(deviceId: String): Boolean {
        if (deviceId.isEmpty() || deviceId == own) return false
        if (deviceId in others) return others[deviceId] == ASKED
        sql.execute(CREATE)
        sql.execute("INSERT OR IGNORE INTO $TABLE (deviceId, app) VALUES (?, '$ASKED')", listOf(deviceId))
        return true
    }

    companion object {
        private const val TABLE = "sync_devices"

        /** Instead of the name of an app. */
        private const val ASKED = "?"

        /** Devices whose app somebody has to know. See [ask]. */
        fun asked(sql: SyncSql): Set<String> = sql.query("SELECT deviceId FROM $TABLE WHERE app = '$ASKED'") { it.text(0)!! }.toHashSet()

        /** With the other tables of a device that syncs. */
        const val CREATE = "CREATE TABLE IF NOT EXISTS $TABLE (deviceId TEXT PRIMARY KEY NOT NULL, app TEXT) WITHOUT ROWID"

        /** As the account lists its devices. One it does not list any more is noted with null, so that nobody asks again. */
        fun remember(sql: SyncSql, devices: Map<String, SyncDevice.Platform?>) {
            sql.execute(CREATE)
            for ((id, platform) in devices) sql.execute("INSERT OR REPLACE INTO $TABLE (deviceId, app) VALUES (?, ?)", listOf(id, NumberingApp.of(platform)?.name))
        }

        fun forget(sql: SyncSql) = sql.execute("DROP TABLE IF EXISTS $TABLE")
    }
}
