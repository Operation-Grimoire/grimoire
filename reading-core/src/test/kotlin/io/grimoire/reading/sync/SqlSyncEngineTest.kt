package io.grimoire.reading.sync

/** Every rule of the engine again, on [SqlSyncStore] over real SQLite. */
class SqlSyncEngineTest : SyncEngineTest() {
    override fun newStore(): TestSyncStore = SqliteSyncStore()
}
