package io.grimoire.app.data.sync

import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import kotlinx.coroutines.CompletableDeferred

/** The service as the runner's tests need it: it refuses every edit, holds no record, and fails when told. */
internal class StandInRemote : SyncRemote {
    val calls = ArrayList<String>()

    /** Each sync call takes the next of these, and fails with it if it is not null. */
    val failures = ArrayDeque<RemoteFailure?>()

    /** In place of the next of [failures], with more in it than its kind. */
    var refusal: SyncRemoteException? = null

    /** Each push takes the next of these, and fails with it. */
    val pushRefusals = ArrayDeque<SyncRemoteException>()

    /** Every edit sent, also one the service never answered. */
    val sent = ArrayList<StampedEdit>()

    /** What the next pull brings, once. */
    val changes = ArrayList<SyncRecord>()

    /** The cursor each pull answers with. */
    var cursor = "cursor"

    /** What the service's clock says in each answer. */
    var serverTime = 0L

    /** When set, a pull waits for it. */
    var hold: CompletableDeferred<Unit>? = null

    private fun answer(call: String) {
        calls += call
        refusal?.let { refusal = null; throw it }
        failures.removeFirstOrNull()?.let { throw SyncRemoteException(it) }
    }

    override suspend fun register(deviceId: String, device: SyncDevice) {
        calls += "register"
    }

    override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse {
        sent += edits
        answer("push ${edits.size}")
        pushRefusals.removeFirstOrNull()?.let { throw it }
        return PushResponse(edits.map { EditResult.Rejected(Rejection.OTHER) }, serverTime)
    }

    override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
        answer("pull")
        hold?.await()
        return PullResponse(changes.toList().also { changes.clear() }, this.cursor, upToDate = true, serverTime = serverTime)
    }

    fun pulls() = calls.count { it == "pull" }
}
