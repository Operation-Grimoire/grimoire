package io.grimoire.app.auth.account

import io.grimoire.reading.sync.SyncBootstrap
import io.grimoire.reading.sync.SyncSession
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** The cell kept for one account: what `GET /v1/bootstrap` answered for it. */
data class StoredCell(val subject: String, val cell: SyncBootstrap)

/** Where the signed-in account's [StoredCell] is kept. One account at a time. */
interface CellStore {
    fun load(): StoredCell?
    fun save(cell: StoredCell)
    fun clear()

    /** Kept in memory only, for tests. */
    class Memory(var stored: StoredCell? = null) : CellStore {
        override fun load() = stored
        override fun save(cell: StoredCell) { stored = cell }
        override fun clear() { stored = null }
    }
}

/**
 * A file the app keeps out of backups and device transfers. It holds only addresses and
 * the account's id: a cell read on another install, or for another account, is asked for
 * again. One that does not read, or names an unsafe address, counts as none.
 */
class FileCellStore(private val file: File) : CellStore {
    @Serializable
    private class Saved(val subject: String, val homeRegion: String, val apiUrl: String, val wsUrl: String)

    @Synchronized
    override fun load(): StoredCell? = try {
        file.takeIf { it.isFile }?.readText()?.let { Json.decodeFromString<Saved>(it) }
            ?.let { StoredCell(it.subject, SyncBootstrap(it.homeRegion, it.apiUrl, it.wsUrl)) }
    } catch (_: Exception) {
        null
    }

    @Synchronized
    override fun save(cell: StoredCell) {
        val text = Json.encodeToString(Saved.serializer(), Saved(cell.subject, cell.cell.homeRegion, cell.cell.apiUrl, cell.cell.wsUrl))
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(file)) {
            file.writeText(text)
            temp.delete()
        }
    }

    @Synchronized
    override fun clear() {
        file.delete()
    }
}

/**
 * The home-region cell of the signed-in account. The app asks `GET /v1/bootstrap` at the
 * default API after sign-in, and for a session saved before it kept cells, and from then on
 * sends sync requests to the cell's `apiUrl` and opens the nudge socket at its `wsUrl`.
 * It never builds an address from the region's name.
 *
 * [fetch] asks the service; it throws when the service or the network fails, which leaves
 * the cell unknown until the next try: requests go to [defaultApiUrl] meanwhile.
 */
class AccountCells(
    private val store: CellStore,
    val defaultApiUrl: String,
    private val fetch: suspend (SyncSession) -> SyncBootstrap,
) {
    /** The cell kept for [subject], or null when none is. */
    fun stored(subject: String): SyncBootstrap? = store.load()?.takeIf { it.subject == subject }?.cell

    /** Asks for the cell of [session]'s account and keeps it. Null, keeping what was kept, when that failed. */
    suspend fun refresh(session: SyncSession): SyncBootstrap? {
        val cell = try {
            fetch(session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        return try {
            store.save(StoredCell(session.accountId, cell))
            cell
        } catch (_: Exception) {
            null
        }
    }

    /** Forgets the kept cell, at sign-out. */
    fun forget() {
        try {
            store.clear()
        } catch (_: Exception) {
            // A cell left behind is for that account only, and is asked for again at sign-in.
        }
    }

    companion object {
        /** Keeps nothing and asks nothing: every request goes to [apiUrl]. */
        fun fixed(apiUrl: String) = AccountCells(CellStore.Memory(), apiUrl) { throw UnsupportedOperationException() }
    }
}
