package io.grimoire.reading

import io.grimoire.reading.sync.SyncLimits

enum class Reason {
    OK, PLACEHOLDER, SHARED, SPLIT, CONFLICT, REPEATED,
    EMPTY, TRUNCATED, UNRECOGNISED, DISPLACED, SAVED, MARK,
    INVALID, UNCLASSIFIED, RESTRICTED, VERIFY, DUPLICATE, NO_OWNER, LABEL, PRIVATE,
}

/** Use the source number, never the position. Widened Float values are normalized here. */
data class Label(val title: String?, val number: Double?)

/**
 * One chapter in a single book. [page] distinguishes overlapping pages of a raw listing.
 * [tie] orders equal numbers. State flags include private values and saved copies.
 * A queued download alone sets none of them.
 */
data class Row(
    val url: String,
    val label: Label,
    val locked: Boolean = false,
    val uploaded: Long = 0,
    val translator: String? = null,
    val tie: Long = 0,
    val body: Boolean = false,
    val place: Boolean = false,
    val mark: Boolean = false,
    val page: Int = 0,
)

/** [verifying] holds exchange until an accepted list confirms a doubtful replacement. */
data class Fact(
    val everLocked: Boolean = false,
    val permanent: Reason? = null,
    val doubted: Boolean = false,
    val verifying: Boolean = false,
)

/**
 * Keep evidence for absent URLs too. [protectedBook] remembers a lock, repeat or doubt.
 * [firstFiltered] covers lists previously filtered by URL. [retry] records the one
 * extra refusal before a list can displace saved text or a reading place.
 */
data class Ledger(
    val urls: Map<String, Fact> = emptyMap(),
    val protectedBook: Boolean = false,
    val firstFiltered: Boolean = false,
    val retry: Boolean = false,
)

data class LinkReport(
    val proposed: Ledger,
    val onRefusal: Ledger,
    val doubts: Map<String, Reason>,
    val bulk: Boolean,
)

/**
 * [priors] maps listed indices to old indices. [news] contains listed indices.
 * [incomplete] means the host has only a partial listing. It cannot report news.
 */
data class Merge(
    val priors: List<Int?>,
    val moves: Map<String, String> = emptyMap(),
    val news: List<Int> = emptyList(),
    val refusal: Reason? = null,
    val incomplete: Boolean = false,
)

enum class Action { KEEP, REFUSE, APPLY }

/**
 * [archive] contains old indices to save before any destructive write.
 * On APPLY delete old rows in neither [Merge.priors] nor [archive].
 */
data class Plan(
    val action: Action,
    val reason: Reason,
    val result: Merge,
    val archive: Set<Int>,
    val ledger: Ledger,
)

enum class Direction { IN, OUT }
enum class Outcome { ALLOW, PRIVATE_BACKUP, HOLD, REJECT }

data class Decision(val outcome: Outcome, val reason: Reason)

/**
 * Evaluate one value at an exact URL. Count owners and repeats before filtering.
 * [valid] includes account, book, original ownership and format checks.
 */
data class Evidence(
    val valid: Boolean,
    val classified: Boolean,
    val url: String,
    val fact: Fact,
    val owners: Int,
    val repeated: Boolean,
    val owner: Row?,
    val offer: Label?,
    val privateValue: Boolean,
)

fun decideSync(direction: Direction, evidence: Evidence): Decision =
    decide(direction, evidence, backup = false)

fun decideBackup(direction: Direction, evidence: Evidence): Decision =
    decide(direction, evidence, backup = true)

private fun decide(direction: Direction, evidence: Evidence, backup: Boolean): Decision = with(evidence) {
    when {
        !valid -> Decision(Outcome.REJECT, Reason.INVALID)
        !classified -> Decision(Outcome.HOLD, Reason.UNCLASSIFIED)
        fact.permanent != null || url.isPlaceholder() -> Decision(Outcome.HOLD, Reason.RESTRICTED)
        fact.verifying -> Decision(Outcome.HOLD, Reason.VERIFY)
        repeated || owners > 1 -> Decision(Outcome.HOLD, Reason.DUPLICATE)
        owners < 0 || (owners == 1) != (owner != null) || (owner != null && owner.url != url) ->
            Decision(Outcome.REJECT, Reason.INVALID)
        owners == 0 && !(backup && direction == Direction.IN) -> Decision(Outcome.HOLD, Reason.NO_OWNER)
        privateValue && !backup -> Decision(Outcome.REJECT, Reason.PRIVATE)
        direction == Direction.IN && owner != null && offer != null &&
            (owner.locked || fact.everLocked || fact.doubted) && !accepts(owner.label, offer, backup) ->
            Decision(Outcome.HOLD, Reason.LABEL)
        privateValue -> Decision(Outcome.PRIVATE_BACKUP, Reason.PRIVATE)
        else -> Decision(Outcome.ALLOW, Reason.OK)
    }
}

private fun accepts(local: Label, offer: Label, backup: Boolean): Boolean {
    val label = if (backup) local else Label(
        SyncLimits.chapterTitle(local.title),
        SyncLimits.chapterNumber(local.number),
    )
    return label.known != null && label.known == offer.known || label.compatibleWith(offer)
}

internal fun String.isPlaceholder(): Boolean = isBlank() || trimStart().startsWith('#')

internal val Label.known: Double?
    get() {
        val n = number?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        if (n % 1.0 == 0.0) return n + 0.0
        val f = n.toFloat()
        return if (f.toDouble() == n) f.toString().toDouble() else n
    }
