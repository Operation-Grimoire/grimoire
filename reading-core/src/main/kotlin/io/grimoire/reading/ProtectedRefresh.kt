package io.grimoire.reading

/**
 * Check the host's single match pass. Never use a rejected pair to find another match.
 * [before] uses the host matcher’s stored row order. Source order need not be stored.
 * [listed] is the normal host listing, after its filters. All indices are zero-based.
 */
fun planProtectedRefresh(before: List<Row>, listed: List<Row>, links: LinkReport, baseline: Merge): Plan {
    val ledger = links.proposed
    val facts = ledger.urls
    fun blocked(url: String) = facts[url]?.permanent != null || url in links.doubts
    fun refuse(reason: Reason): Plan {
        val retained = links.onRefusal
        return Plan(
            Action.REFUSE, reason,
            Merge(List(listed.size) { null }, refusal = reason, incomplete = baseline.incomplete),
            emptySet(), if (reason == Reason.DISPLACED) retained.copy(retry = true) else retained,
        )
    }

    // An unchanged ambiguous listing can keep its local rows without assigning any new owner.
    if (ledger.protectedBook && !baseline.incomplete && before.size == listed.size) {
        val seen = HashSet<String>()
        if (before.any { blocked(it.url) || !seen.add(it.url) }) {
            before.sameListing(listed)?.let {
                return Plan(Action.KEEP, Reason.OK, Merge(it), emptySet(), ledger)
            }
        }
    }
    baseline.refusal?.let { return refuse(it) }
    require(baseline.priors.size == listed.size)
    val original = if (baseline.incomplete && baseline.news.isNotEmpty()) baseline.copy(news = emptyList()) else baseline
    if (!ledger.protectedBook) return Plan(Action.APPLY, Reason.OK, original, emptySet(), ledger)

    val claimed = BooleanArray(before.size)
    var changed = false
    val keepNews = mutableSetOf<Int>()
    val priors = baseline.priors.mapIndexed { i, at ->
        if (at == null) return@mapIndexed null
        val a = before[at]
        val b = listed[i]
        val mismatch = a.url != b.url && !links.bulk && (facts[a.url]?.everLocked == true || facts[b.url]?.everLocked == true) &&
                !a.label.compatibleWith(b.label)
        if (blocked(a.url) || blocked(b.url) || mismatch) {
            if (!mismatch && !blocked(b.url)) keepNews.add(i)
            changed = true
            null
        } else {
            claimed[at] = true
            at
        }
    }

    val archive = displaced(before, listed, links, priors, claimed) ?: return refuse(Reason.DISPLACED)
    val reason = when {
        archive.isEmpty() -> Reason.OK
        archive.any { before[it].body || before[it].place } -> Reason.SAVED
        else -> Reason.MARK
    }
    val result = if (changed) {
        Merge(
            priors, moves(before, listed, priors),
            if (baseline.incomplete) emptyList() else {
                // A discarded placeholder must not swallow the notice for its unlocked chapter.
                val fresh = notices(before, listed, priors, claimed)
                if (keepNews.isEmpty()) fresh
                else (fresh.filterNot { it in keepNews } + baseline.news.filter { it in keepNews }).sorted()
            },
            incomplete = baseline.incomplete,
        )
    } else original
    val news = result.news.filterNot {
        val url = listed[it].url
        blocked(url) || facts[url]?.verifying == true
    }
    val accepted = if (news.size == result.news.size) result else result.copy(news = news)
    return Plan(Action.APPLY, reason, accepted, archive, ledger.withMoves(accepted.moves))
}

// Null requests the single retry before displacing saved text or a reading place.
private fun displaced(
    before: List<Row>,
    listed: List<Row>,
    links: LinkReport,
    priors: List<Int?>,
    claimed: BooleanArray,
): Set<Int>? {
    if (claimed.all { it }) return emptySet()
    val facts = links.proposed.urls
    val old = before.groupBy { it.url }
    val fresh by lazy(LazyThreadSafetyMode.NONE) { listed.groupBy { it.url } }
    var newRestriction = false
    var newLock = false
    for ((i, row) in listed.withIndex()) {
        if (priors[i] != null || row.url in old) continue
        if (facts[row.url]?.permanent != null) newRestriction = true
        if (row.locked) newLock = true
    }

    // Compare each group once, even if thousands of rows share a link.
    val changedGroups = mutableMapOf<String, Boolean>()
    fun changedGate(url: String): Boolean = changedGroups.getOrPut(url) {
        val reason = facts[url]?.permanent
        if (reason != Reason.PLACEHOLDER && reason != Reason.SHARED) return@getOrPut false
        val group = fresh[url] ?: return@getOrPut false
        old.getValue(url).sameListing(group) == null
    }

    val archive = mutableSetOf<Int>()
    for ((i, row) in before.withIndex()) {
        if (claimed[i]) continue
        if (row.body || row.place) {
            if (!links.onRefusal.retry && (newRestriction || changedGate(row.url))) return null
            archive.add(i)
        } else if (row.mark) {
            val fact = facts[row.url]
            val risk = fact?.permanent != null || fact?.everLocked == true || fact?.doubted == true
            if (newRestriction || newLock || risk || old.getValue(row.url).size > 1) archive.add(i)
        }
    }
    return archive
}

private data class SourceFields(
    val url: String, val title: String?, val number: Double?, val locked: Boolean, val uploaded: Long, val translator: String?,
)

// Match identical occurrences in stored order, even if the source interleaves links differently.
private fun List<Row>.sameListing(other: List<Row>): List<Int>? {
    if (size != other.size) return null
    fun Row.fields() = SourceFields(url, label.title, label.known, locked, uploaded, translator)
    val available = HashMap<SourceFields, ArrayDeque<Int>>()
    for (i in indices) available.getOrPut(this[i].fields()) { ArrayDeque() }.addLast(i)
    return other.map { available[it.fields()]?.removeFirstOrNull() ?: return null }
}

private fun Ledger.withMoves(moves: Map<String, String>): Ledger {
    if (moves.isEmpty()) return this
    val updated = urls.toMutableMap()
    for ((from, to) in moves) {
        if (urls[from]?.everLocked == true) updated[to] = (urls[to] ?: Fact()).copy(everLocked = true)
    }
    return copy(urls = updated)
}

private fun moves(before: List<Row>, listed: List<Row>, priors: List<Int?>): Map<String, String> {
    val old = before.groupingBy { it.url }.eachCount()
    val fresh = listed.groupingBy { it.url }.eachCount()
    return buildMap {
        for ((i, at) in priors.withIndex()) {
            if (at == null) continue
            val from = before[at].url
            val to = listed[i].url
            if (from !in fresh && old[from] == 1 && fresh[to] == 1) put(from, to)
        }
    }
}

// A missing chapter between surviving rows leaves one place for a replacement.
// A lone loss at the end leaves none. Unlocks always count as news.
private fun notices(
    before: List<Row>,
    listed: List<Row>,
    priors: List<Int?>,
    claimed: BooleanArray,
): List<Int> {
    if (before.isEmpty()) return emptyList()
    fun order(rows: List<Row>) = rows.indices.sortedWith(compareBy({ rows[it].label.known }, { rows[it].tie }))
    val gaps = IntArray(before.size + 1)
    var after = 0
    for (i in order(before)) {
        if (claimed[i]) after = i + 1 else gaps[after]++
    }
    if (gaps[after] == 1) gaps[after] = 0

    after = 0
    val news = mutableListOf<Int>()
    for (i in order(listed)) {
        val at = priors[i]
        if (at != null) {
            after = at + 1
            if (before[at].locked && !listed[i].locked) news.add(i)
        } else if (gaps[after] > 0) {
            gaps[after]--
        } else news.add(i)
    }
    return news.sorted()
}
