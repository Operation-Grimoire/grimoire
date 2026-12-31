package io.grimoire.reading

/**
 * Inspect the raw listing before any URL filter. Supply one successful response per page.
 * Classify stored rows with checkLinks(stored, emptyList(), past).onRefusal.
 * Keep [LinkReport.onRefusal] if the host rejects it. Only accepted lists confirm a change.
 */
fun checkLinks(before: List<Row>, raw: List<Row>, past: Ledger): LinkReport {
    val facts = past.urls.toMutableMap()
    val old = Snapshot(before, facts)
    val fresh = Snapshot(withoutPageOverlap(raw), facts)
    val observed = past.copy(
        urls = facts,
        protectedBook = past.protectedBook || old.hasRepeats || fresh.hasRepeats ||
            facts.values.any { it.everLocked || it.doubted || it.verifying || it.permanent != null },
    )
    val doubts = mutableMapOf<String, Reason>()
    val changes = mutableMapOf<String, Fact>()
    var pairs = 0
    var conflicts = 0
    var changed = 0
    var candidate: String? = null
    val sameUrls = old.urls == fresh.urls

    for (url in old.urls) {
        val fact = facts[url]
        if (fact?.permanent != null) continue
        val a = old.single(url) ?: continue
        val b = fresh.single(url) ?: continue
        pairs++
        if (fact?.verifying == true && a.sameObservation(b)) changes[url] = fact.copy(verifying = false)
        if (a.label == b.label) continue
        val from = a.label.known
        val to = b.label.known
        val renumbered = from != null && to != null && from != to
        val conflict = !a.label.compatibleWith(b.label)
        if (renumbered || conflict) changed++
        if (!conflict) continue
        conflicts++

        val watched = fact?.everLocked == true || fact?.doubted == true
        if (sameUrls) {
            if (watched && renumbered) candidate = url
        } else if ((watched || past.firstFiltered) &&
            !(renumbered && a.label.sameExceptNumber(b.label)) && old.wordsMoved(a, fresh)
        ) {
            doubts[url] = Reason.SPLIT
        }
    }
    // A change to a whole list can look like a reused link in each individual row.
    if (changed == 1 && candidate != null) doubts[candidate] = Reason.CONFLICT
    for (url in doubts.keys) {
        val fact = facts[url] ?: Fact()
        changes[url] = if (fact.doubted) fact.copy(permanent = Reason.REPEATED, verifying = false)
        else fact.copy(doubted = true, verifying = true)
    }
    val accepted = Ledger(
        urls = if (changes.isEmpty()) facts else facts + changes,
        protectedBook = observed.protectedBook || doubts.isNotEmpty(),
    )
    return LinkReport(accepted, observed, doubts, bulk = conflicts >= 3 && conflicts * 2 >= pairs)
}

private class Snapshot(private val rows: List<Row>, facts: MutableMap<String, Fact>) {
    private val first = HashMap<String, Row>(rows.size * 2)
    private val repeated = HashSet<String>()
    val urls: Set<String> get() = first.keys
    val hasRepeats: Boolean get() = repeated.isNotEmpty()

    init {
        for (row in rows) {
            val url = row.url
            val prior = first.putIfAbsent(url, row)
            if (prior != null) repeated.add(url)
            val reason = when {
                url.isPlaceholder() -> Reason.PLACEHOLDER
                prior != null && (!prior.sameObservation(row) || row.locked && row.label.known == null) -> Reason.SHARED
                else -> null
            }
            if (reason != null || row.locked) {
                val fact = facts[url] ?: Fact()
                facts[url] = fact.copy(
                    everLocked = fact.everLocked || row.locked,
                    permanent = fact.permanent ?: reason,
                    verifying = fact.verifying && reason == null,
                )
            }
        }
    }

    fun single(url: String): Row? = if (url in repeated) null else first[url]

    // Build only if a watched title changed and the list has different URLs.
    private val uniqueWords by lazy(LazyThreadSafetyMode.NONE) {
        val byWords = HashMap<String, String?>()
        for (row in rows) {
            val text = row.label.words()
            byWords[text] = if (text in byWords) null else row.url
        }
        byWords
    }

    fun wordsMoved(row: Row, fresh: Snapshot): Boolean {
        val words = row.label.words()
        if (words.isEmpty() || uniqueWords[words] != row.url) return false
        val destination = fresh.uniqueWords[words] ?: return false
        return destination !in urls
    }
}

private fun Row.sameObservation(other: Row) =
    locked == other.locked && label.known == other.label.known &&
        label.title.orEmpty().trim() == other.label.title.orEmpty().trim()

private data class Observation(val url: String, val title: String, val number: Double?, val locked: Boolean)

// Keep the largest count on any one page. A page boundary can repeat even a locked row.
private fun withoutPageOverlap(raw: List<Row>): List<Row> {
    if (raw.all { it.page == 0 }) return raw
    val highest = HashMap<Observation, Int>()
    return buildList {
        for (page in raw.groupBy { it.page }.values) {
            val onPage = HashMap<Observation, Int>()
            for (row in page) {
                val key = Observation(row.url, row.label.title.orEmpty().trim(), row.label.known, row.locked)
                val count = (onPage[key] ?: 0) + 1
                onPage[key] = count
                if (count > (highest[key] ?: 0)) {
                    highest[key] = count
                    add(row)
                }
            }
        }
    }
}
