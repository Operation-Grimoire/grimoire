package io.grimoire.reading.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A message of the Sync Nudge WebSocket. A nudge carries no account data: it only says
 * that the account's sequence reached [Sync.seq], so a device behind it pulls. The HTTP
 * pull stays the one source of truth.
 */
sealed interface NudgeFrame {
    /** `{"type":"sync","seq":N}`: the account's head is now [seq]. */
    data class Sync(val seq: Long) : NudgeFrame

    /** `{"type":"pong"}`: the answer to [PING]. */
    data object Pong : NudgeFrame

    /**
     * `{"type":"reconnect"}`: the answer to [PING] on a socket the service has given up. It
     * brings no more nudges, and some may be lost: open another one and fetch.
     */
    data object Reconnect : NudgeFrame

    companion object {
        /** What a client sends to keep its socket open: the service answers [Pong]. */
        const val PING = """{"action":"ping"}"""

        /** The frame [text] is, or null for anything else: a later kind, or one that does not read. */
        fun parse(text: String): NudgeFrame? {
            val frame = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null
            val type = (frame["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return when (type) {
                "sync" -> (frame["seq"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    ?.takeIf { it >= 0 }?.let(::Sync)
                "pong" -> Pong
                "reconnect" -> Reconnect
                else -> null
            }
        }
    }
}

/**
 * The sequence a sync cursor stands at, read from the service's `c1.<epoch>.<seq>` form
 * (with an optional `.<fullFrom>` while a full pull is under way). Null for no cursor or
 * one of another form: a device that cannot tell how far it is pulls on every nudge.
 */
fun cursorSeq(cursor: String?): Long? = cursorPart(cursor, 2)

/** Which life of the account's data a sync cursor belongs to, see [cursorSeq]. A reset begins the next one. */
internal fun cursorEpoch(cursor: String?): Long? = cursorPart(cursor, 1)

private fun cursorPart(cursor: String?, index: Int): Long? {
    val parts = cursor?.split('.') ?: return null
    if (parts.size !in 3..4 || parts[0] != "c1") return null
    return parts[index].toLongOrNull()?.takeIf { it >= 0 }
}
