package io.grimoire.reading

/**
 * Portable examples. Supply a host's normal merge to exercise it too.
 * Without a host the examples supply the proposed priors, moves and news themselves.
 */
class ChapterRuleVectors(private val host: ((List<Row>, List<Row>) -> Merge)? = null) {
    private fun row(url: String, title: String, n: Int? = null, locked: Boolean = false) =
        Row(url, Label(title, n?.toDouble()), locked)

    private fun refresh(old: List<Row>, next: List<Row>, proposal: Merge, past: Ledger = Ledger()): Plan =
        planProtectedRefresh(old, next, checkLinks(old, next, past), host?.invoke(old, next) ?: proposal)

    private val rain = row("/1", "Rain", 1)
    private val dawn = row("/sub", "Dawn", 2, locked = true)
    private val noon = row("/sub", "Noon", 3, locked = true)
    private val fire = row("/3", "Fire", 3)

    fun gates() {
        fun marked(vararg rows: Row) = rows.map { it.copy(mark = true) }
        // G1 and G3 can be ordinary edits. A lone rolling link can inherit the old mark.
        val rename = refresh(marked(rain, dawn, fire), listOf(rain, row("/sub", "Noon", 2, true), fire),
            Merge(listOf(0, 1, 2)))
        check(rename.result.priors[1] == 1 && rename.ledger.urls.getValue("/sub") == Fact(everLocked = true))

        val reveal = dawn.copy(url = "/dawn", locked = false)
        val split = refresh(marked(rain, dawn), listOf(rain, reveal, noon), Merge(listOf(0, null, 1)))
        check(split.archive == setOf(1) && split.result.priors == listOf(0, null, null)) // G2
        check(split.ledger.urls.getValue("/sub").verifying && split.result.news == listOf(1))

        val one = row("/1", "Chapter 1", 1)
        val two = row("/sub", "Chapter 2", 2, true)
        val inserted = refresh(marked(one, two), listOf(one, row("/2", "Chapter 2", 2),
            row("/sub", "Chapter 3", 3, true)), Merge(listOf(0, null, 1), news = listOf(1)))
        check(inserted.result.priors.last() == 1 && inserted.archive.isEmpty()) // G3

        val paid = row("/sub", "Paid", locked = true)
        for ((a, b) in listOf(dawn to noon, paid to paid)) { // G4, G5
            val plan = refresh(marked(rain, a, b), listOf(rain, b), Merge(listOf(0, 1)))
            check(plan.action == Action.APPLY && plan.archive == setOf(1, 2))
            check(plan.ledger.urls.getValue("/sub").permanent == Reason.SHARED)
            check(plan.result.priors == listOf(0, null))
        }

        // G6. A previous URL filter could have hidden a sibling, even without a lock.
        val login = row("/login", "Dawn", 2)
        val replacement = row("/login", "Noon", 3)
        val past = Ledger(firstFiltered = true)
        for (tail in listOf(listOf(reveal, replacement), listOf(replacement, reveal))) {
            val next = listOf(rain) + tail
            val old = marked(rain, login)
            val proposal = Merge(next.map { if (it == rain) 0 else if (it == replacement) 1 else null })
            val plan = refresh(old, next, proposal, past)
            check(plan.result.priors == listOf(0, null, null) && plan.archive == setOf(1))
            check(plan.ledger.urls.getValue("/login").verifying && !plan.ledger.firstFiltered)
            check(refresh(old, next, proposal).result.priors == proposal.priors)
        }
    }

    fun correctedListings() {
        val old = (1..8).map { n ->
            row(if (n <= 4) "/c/$n" else "#locked-$n", "Chapter $n: Story $n", n, n > 4)
        }
        val unlocked = old.toMutableList().apply { this[4] = this[4].copy(url = "/c/5", locked = false) }
        val notice = refresh(old, unlocked, Merge(old.indices.toList(), news = listOf(4)))
        check(notice.result.news == listOf(4) && notice.result.priors[4] == null)

        val ending = row("/b", "Ending")
        val stored = (old.take(4) + ending + old.drop(4)).map { it.copy(label = it.label.copy(number = null), mark = true) }
        val same = refresh(stored, stored.take(4) + stored.drop(5) + stored[4], Merge(emptyList()))
        check(same.action == Action.KEEP && same.result.priors == listOf(0, 1, 2, 3, 5, 6, 7, 8, 4))
        check(same.archive.isEmpty())

        for (prefix in listOf("Volume One Chapter", "My Novel Chapter", "Side Story")) {
            for (locks in listOf(false, true)) {
                fun chapter(i: Int, n: Int) = row("/u$i", "$prefix $n", n, locks && i > 20)
                val before = (1..30).map { chapter(it, it).copy(mark = true) }
                val listed = before.take(23) + chapter(24, 24).copy(url = "/new") +
                    (24..30).map { chapter(it, it + 1) }
                val expected = Merge((0..22).toList() + listOf(null) + (23..29).toList(), news = listOf(23))
                val result = refresh(before, listed, expected, Ledger(firstFiltered = !locks))
                check(result.result == expected && result.archive.isEmpty())
            }
        }

        val owner = dawn.copy(label = Label("Dawn", 12.1f.toDouble()))
        val offer = Evidence(true, true, owner.url, Fact(), 1, false, owner, Label("Noon", 12.1), false)
        check(decideSync(Direction.IN, offer).outcome == Outcome.ALLOW)
        check(decideBackup(Direction.IN, offer).outcome == Outcome.ALLOW)
    }

    fun ordinary() {
        val words = ("moon river iron glass winter ember raven crown hollow silver thorn dusk " +
            "harbor lantern wolf ash tide mirror oath storm").split(' ')
        val translated = listOf(
            15, 16, 17, 18, 19, 20, 21, 22, 23, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 90,
            91, 92, 93, 94, 95, 96, 0, 1, 2, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64, 86,
        )
        val numbers = (1..60).toList()
        for (example in 1..8) {
            val unlock = example >= 7
            fun chapter(n: Int, fresh: Boolean): Row {
                val number = when {
                    fresh && example == 4 -> n + 1
                    fresh && example == 5 && n > 20 -> n - 1
                    else -> n
                }
                val a = words[(n - 1) % 20]
                val b = words[(7 * n + n / 20 - 1) % 20]
                val full = "Chapter $number: $a $b ${'a' + n % 26}${n / 26}"
                val title = when {
                    fresh && (example == 1 && n == 30 || example == 2 && n == 55) -> full + "e"
                    fresh && example == 3 -> "Глава $n ${translated[n - 1]}"
                    example == 6 -> if (fresh) "Volume One $full" else "Vol 1 $full"
                    !fresh && unlock && n > 50 -> "Chapter $number"
                    else -> full
                }
                return row("/c/$n", title, number, n > 50 && !(fresh && unlock))
            }
            val old = numbers.map {
                chapter(it, false).copy(mark = example != 8 || it <= 45, body = it < 50 && it % 7 == 1)
            }
            val history = if (example == 2 || example == 8) Ledger()
                else Ledger(old.take(50).associate { it.url to Fact(everLocked = true) }, protectedBook = true)
            val kept = numbers.filterNot { example == 5 && it == 20 }
            val next = kept.map { chapter(it, true) }.toMutableList()
            val prior = kept.mapTo(mutableListOf<Int?>()) { it - 1 }
            if (example == 4) {
                next.add(0, row("/p", "Prologue", 1))
                prior.add(0, null)
            }
            val news = when {
                example == 4 -> listOf(0)
                unlock -> (50..59).toList()
                else -> emptyList()
            }
            val expected = Merge(prior, news = news)
            val plan = refresh(old, next, expected, history)
            check(plan.action == Action.APPLY && plan.result == expected) { "O$example: ${plan.result}" }
            check(plan.archive == if (example == 5) setOf(19) else emptySet())
            check(plan.ledger.urls.values.none { it.doubted || it.permanent != null })
        }
    }

    fun doubts() {
        val old = listOf(dawn.copy(mark = true, body = true, place = true))
        val first = refresh(old, listOf(noon), Merge(listOf(0))) // S1
        check(first.reason == Reason.SAVED && first.archive == setOf(0))
        check(first.result.priors == listOf(null) && first.result.news.isEmpty())
        check(first.ledger.urls.getValue("/sub") == Fact(everLocked = true, doubted = true, verifying = true))

        val sibling = row("/x", "New", 4)
        val stable = refresh(listOf(noon), listOf(noon, sibling), Merge(listOf(0, null), news = listOf(1)), first.ledger)
        check(stable.result.news == listOf(1) && stable.ledger.urls.getValue("/sub") ==
            Fact(everLocked = true, doubted = true)) // S2
        val dusk = row("/sub", "Dusk", 4, true)
        val second = refresh(listOf(noon.copy(mark = true), sibling), listOf(dusk, sibling),
            Merge(listOf(0, 1)), stable.ledger)
        check(second.ledger.urls.getValue("/sub").permanent == Reason.REPEATED)
        check(second.action == Action.APPLY && second.archive == setOf(0)) // S3
        val more = refresh(listOf(dusk), listOf(dusk, row("/tail", "Tail", 5)),
            Merge(listOf(0, null), news = listOf(1)), second.ledger)
        check(more.result.news == listOf(1) && more.result.priors == listOf(null, null)) // S4

        val gone = row("/gone", "Gone", 2)
        val arrival = listOf(rain, noon)
        val queued = refresh(listOf(rain, gone), arrival, Merge(listOf(0, null)))
        check(queued.action == Action.APPLY && queued.archive.isEmpty()) // S5
        val free = refresh(listOf(rain, gone.copy(mark = true, body = true)), listOf(rain), Merge(listOf(0)))
        check(free.action == Action.APPLY && free.archive.isEmpty()) // S6
        val marked = refresh(listOf(rain, gone.copy(mark = true)), arrival, Merge(listOf(0, null)))
        check(marked.reason == Reason.MARK && marked.archive == setOf(1)) // S7
    }

    fun conflictingChanges() {
        fun classify(old: List<Row>, next: List<Row>) = checkLinks(old, next, Ledger())
        val empty = row("/sub", "Dawn", locked = true)
        check(classify(listOf(empty), listOf(noon)).doubts.isEmpty())
        check(classify(listOf(dawn), listOf(row("/sub", "Noon", locked = true))).doubts.isEmpty())
        check(classify(listOf(dawn), listOf(row("/sub", "Dawn", 3, true))).doubts.isEmpty())
        check(classify(listOf(dawn, fire), listOf(noon, row("/3", "Ice", 3))).doubts.isEmpty())
        check(classify(listOf(dawn, fire), listOf(noon, row("/3", "Fire", 4))).doubts.isEmpty())
        check(classify(listOf(dawn), listOf(noon, fire)).doubts.isEmpty())
        val other = row("/free", "Dawn", 1)
        check(classify(listOf(dawn, other), listOf(noon, other)).doubts["/sub"] == Reason.CONFLICT)
        val reveal = row("/open", "Chapter 2: Dawn", 2)
        check(classify(listOf(dawn), listOf(noon, reveal)).doubts["/sub"] == Reason.SPLIT)
        check(classify(listOf(dawn, other), listOf(noon, reveal)).doubts.isEmpty())
        check(classify(listOf(dawn), listOf(noon, reveal, other)).doubts.isEmpty())
        val refused = classify(listOf(dawn), listOf(noon)).onRefusal
        check(!refused.urls.getValue("/sub").doubted)
        val justOnce = checkLinks(listOf(dawn), listOf(noon), refused).proposed
        val unconfirmed = checkLinks(listOf(noon), listOf(noon.copy(locked = false)), justOnce).proposed
        check(unconfirmed.urls.getValue("/sub").verifying)
        check(checkLinks(listOf(noon), listOf(noon), justOnce).proposed.urls.getValue("/sub").permanent == null)
    }

    fun protectedRefresh() {
        val paid = row("#", "Paid", locked = true)
        val saved = row("/2", "Dawn", 2).copy(body = true)
        val gate = row("#", "Dawn", 1, true)
        val dusk = row("#", "Dusk", 2, true)
        val revealed = row("/dawn", "Dawn", 1)
        val hidden = listOf(paid, row("#", "Subscribers only", locked = true))
        val refused = refresh(listOf(saved), hidden, Merge(listOf(null, null))) // 1
        check(refused.action == Action.REFUSE && refused.reason == Reason.DISPLACED && refused.ledger.retry)
        check(refused.archive.isEmpty() && refused.result.news.isEmpty())
        val retry = refresh(listOf(saved), hidden, Merge(listOf(null, null)), refused.ledger)
        check(retry.action == Action.APPLY && retry.archive == setOf(0) && !retry.ledger.retry)

        val book = (1..30).map { row("/$it", if (it == 30) "Sunrise" else "Chapter $it", it).copy(body = it == 30) }
        val login = book.dropLast(1) + row("/login", "Subscribers only", 30, true)
        val last = refresh(book, login, Merge((0..28).toList() + listOf(null))) // 2
        check(last.action == Action.APPLY && last.archive == setOf(29))
        val rolling = refresh(listOf(row("#", "Dawn", locked = true).copy(mark = true)),
            listOf(row("/dawn", "Dawn"), row("#", "Noon", locked = true)), Merge(listOf(null, 0)))
        check(rolling.archive == setOf(0) && rolling.result.priors.all { it == null }) // 3

        val preview = row("#", "Subscribers only", 2, true)
        val next = listOf(rain, row("/2", "Noon", 2), preview.copy(label = Label("Subscribers only", 3.0)))
        val numbered = refresh(listOf(rain, preview.copy(mark = true)), next, Merge(listOf(0, null, 1)))
        check(numbered.archive == setOf(1) && numbered.result.priors.last() == null) // 4
        val older = row("#", "Paid", 2, true).copy(place = true)
        val newer = row("#", "Paid", 3, true)
        check(refresh(listOf(older), listOf(newer), Merge(listOf(0))).reason == Reason.DISPLACED) // 5
        for (rows in listOf(listOf(older, newer), listOf(paid, paid))) { // 6
            check(refresh(listOf(saved), rows, Merge(listOf(null, null))).reason == Reason.DISPLACED)
        }

        val released = listOf(revealed, dusk)
        val downloaded = gate.copy(body = true, mark = true)
        val swap = refresh(listOf(downloaded, row("/dusk", "Dusk")), released, Merge(listOf(null, 0)))
        check(swap.reason == Reason.DISPLACED && swap.result.moves.isEmpty()) // 7
        val identical = listOf(row("/a", "One").copy(body = true), row("/b", "One"))
        val one = row("#", "One", locked = true)
        check(refresh(identical, listOf(one, one), Merge(listOf(null, null))).action == Action.REFUSE) // 8
        val signedOut = listOf(row("/login", "Dawn", locked = true), row("/login", "Noon", locked = true))
        check(refresh(listOf(saved, row("/noon", "Noon", 3)), signedOut, Merge(listOf(0, 1))).reason ==
            Reason.DISPLACED) // 9

        val interlude = row("#", "Interlude", 2, true)
        val third = row("/three", "Interlude", 3).copy(mark = true, body = true)
        val switch = refresh(listOf(gate, interlude, third),
            listOf(gate, row("/two", "Interlude", 2), row("#", "Interlude", 3, true)), Merge(listOf(0, null, 2)))
        check(switch.archive == setOf(2) && 2 !in switch.result.priors) // 10
        for (n in listOf(2, 3, 30)) { // 11
            val corrected = refresh(listOf(revealed.copy(mark = true), revealed),
                listOf(revealed) + (2..n).map { row("/$it", "Scene $it", it) }, Merge(List(n) { if (it == 0) 0 else null }))
            check(corrected.action == Action.APPLY && corrected.result.priors.first() == 0)
        }

        val removed = refresh(listOf(row("/2", "Gone", 2).copy(mark = true)), listOf(newer, row("#", "Paid", 4, true)),
            Merge(listOf(null, null)))
        check(removed.reason == Reason.MARK && removed.archive == setOf(0)) // 12
        val many = (1..3000).map { row("#", "Paid", it, true).copy(mark = it == 17) }
        val reversed = many.reversed().mapIndexed { i, r -> r.copy(url = "/${3000 - i}", locked = false) }
        val lost = refresh(many, reversed, Merge(many.indices.reversed().toList()))
        check(lost.action == Action.APPLY && lost.archive == setOf(16) && lost.result.priors.all { it == null }) // 13
        val free = row("#", "One")
        val ambiguous = refresh(listOf(free, free.copy(body = true)), listOf(free.copy(url = "/one"), free),
            Merge(listOf(null, 0)))
        check(ambiguous.action == Action.REFUSE) // 14
        val unlocked = refresh(listOf(downloaded, dusk), released, Merge(listOf(null, 0))) // 15
        check(unlocked.reason == Reason.DISPLACED)
        val again = refresh(listOf(downloaded, dusk), released, Merge(listOf(null, 0)), unlocked.ledger)
        check(again.archive == setOf(0) && again.result.moves.isEmpty())

        val repeats = listOf(rain, rain, fire)
        val unchanged = refresh(repeats.map { it.copy(mark = true) }, repeats, Merge(listOf(0, null, 2)))
        check(unchanged.action == Action.KEEP && unchanged.result == Merge(listOf(0, 1, 2))) // 16
        val mixed = refresh(listOf(revealed.copy(url = "/old"), gate.copy(mark = true), dusk.copy(mark = true)),
            listOf(gate, Row("/new", Label("Dawn", 1.5)), dusk), Merge(listOf(1, 0, 2)))
        check(mixed.archive == setOf(1, 2) && mixed.result.priors.none { it == 1 || it == 2 }) // 17
        val sibling = listOf(gate, dusk)
        for (value in listOf(gate.copy(place = true), downloaded)) { // 18
            val before = listOf(value, dusk)
            val first = refresh(before, listOf(dusk), Merge(listOf(0)))
            check(first.reason == Reason.DISPLACED)
            check(refresh(before, listOf(dusk), Merge(listOf(0)), first.ledger).archive == setOf(0))
        }
        check(refresh(sibling, listOf(dusk), Merge(listOf(0))).result.priors.single() == null)
        check(refresh(listOf(gate.copy(mark = true)), sibling, Merge(listOf(0, null))).archive == setOf(0))
    }

    fun pagingAndRefusals() {
        fun inspect(vararg rows: Row) = checkLinks(emptyList(), rows.toList(), Ledger()).proposed
        val paid = row("/pay", "Paid", locked = true)
        val overlap = paid.copy(page = 1, uploaded = 10, translator = "new", label = Label(" Paid ", null))
        check(inspect(paid, overlap).urls.getValue("/pay") == Fact(everLocked = true))
        check(inspect(paid, overlap, overlap).urls.getValue("/pay").permanent == Reason.SHARED)
        check(inspect(dawn, dawn).urls.getValue("/sub").permanent == null)
        check(inspect(dawn, noon.copy(page = 1)).urls.getValue("/sub").permanent == Reason.SHARED)
        check(inspect(rain, rain.copy(page = 1, label = Label("Snow", 1.0))).urls.getValue("/1").permanent == Reason.SHARED)
        check(inspect(rain, rain.copy(locked = true)).urls.getValue("/1").permanent == Reason.SHARED)
        check(!inspect(rain, rain.copy(page = 1)).protectedBook)
        val ordinary = Ledger(mapOf(rain.url to Fact()))
        check(!checkLinks(listOf(rain), listOf(fire), ordinary).proposed.protectedBook)
        check(inspect(row(" #locked-2", "Two")).urls.getValue(" #locked-2").permanent == Reason.PLACEHOLDER)

        val past = Ledger(firstFiltered = true, retry = true)
        val links = checkLinks(listOf(dawn), listOf(noon), past)
        check(links.doubts["/sub"] == Reason.CONFLICT)
        for (why in listOf(Reason.EMPTY, Reason.TRUNCATED, Reason.UNRECOGNISED)) {
            val rejection = planProtectedRefresh(listOf(dawn), listOf(noon), links,
                Merge(listOf(0), news = listOf(0), refusal = why))
            check(rejection.action == Action.REFUSE && rejection.reason == why && rejection.result.news.isEmpty())
            check(rejection.ledger.firstFiltered && rejection.ledger.retry)
            check(rejection.ledger.urls.getValue("/sub") == Fact(everLocked = true))
        }
        val gate = row("#", "Paid", locked = true)
        val old = listOf(rain.copy(body = true), gate)
        val next = listOf(gate, fire)
        val removed = planProtectedRefresh(old, next, checkLinks(old, next, Ledger()), Merge(listOf(1, null)))
        check(removed.action == Action.APPLY && removed.archive == setOf(0))

        val raw = listOf(dawn, noon)
        val filtered = planProtectedRefresh(emptyList(), listOf(dawn), checkLinks(emptyList(), raw, Ledger()),
            Merge(listOf(null), news = listOf(0)))
        check(filtered.ledger.urls.getValue("/sub").permanent == Reason.SHARED && filtered.result.news.isEmpty())
    }

    fun movesAndNotices() {
        val last = dawn.copy(body = true)
        val old = listOf(rain, last, fire)
        val moved = noon.copy(url = "/new", locked = false)
        val next = listOf(rain, moved, fire, row("/4", "Four", 4))
        val baseline = Merge(listOf(0, 1, 2, null), mapOf("/sub" to "/new"), listOf(1, 3))
        val plan = planProtectedRefresh(old, next, checkLinks(old, next, Ledger()), baseline)
        check(plan.result == Merge(listOf(0, null, 2, null), news = listOf(3)) && plan.archive == setOf(1))
        val incomplete = planProtectedRefresh(old, next, checkLinks(old, next, Ledger()), baseline.copy(incomplete = true))
        check(incomplete.result.news.isEmpty())

        val sameWords = next.toMutableList().also { it[1] = row("/new", "Chapter 2: Dawn", 2) }
        val changedUrl = planProtectedRefresh(old, sameWords, checkLinks(old, sameWords, Ledger()), baseline)
        check(changedUrl.result == baseline && changedUrl.ledger.urls.getValue("/new").everLocked)
        check(changedUrl.ledger.urls.getValue("/sub").everLocked)

        val common = (1..6).map { row("/c/$it", "Chapter $it: Original", it) }
        val prior = common + last
        for (changed in 2..3) {
            val fresh = common.mapIndexed { i, r -> if (i < changed) row(r.url, "Chapter ${i + 1}: Glace", i + 1) else r } + moved
            val report = checkLinks(prior, fresh, Ledger())
            val proposal = Merge(prior.indices.toList(), mapOf("/sub" to "/new"))
            val result = planProtectedRefresh(prior, fresh, report, proposal)
            check(report.bulk == (changed == 3) && (result.result.priors.last() == 6) == report.bulk)
        }

        val gate = row("#", "Paid", locked = true)
        val withGate = listOf(dawn, gate)
        val after = listOf(row("/new", "Dawn", 2), gate, fire)
        val proposed = Merge(listOf(0, 1, null), mapOf("/sub" to "/new"))
        val rebuilt = planProtectedRefresh(withGate, after, checkLinks(withGate, after, Ledger()), proposed)
        check(rebuilt.result.moves == proposed.moves && rebuilt.result.news == listOf(0, 2))
    }

    private fun evidence(rows: List<Row>, offer: Row, past: Ledger = Ledger()): Evidence {
        val owners = rows.filter { it.url == offer.url }
        val facts = checkLinks(rows, emptyList(), past).onRefusal.urls
        return Evidence(true, true, offer.url, facts[offer.url] ?: Fact(), owners.size, false,
            owners.singleOrNull(), offer.label, false)
    }

    fun exchangeCases() {
        val a = row("/pay", "Dawn", locked = true)
        val b = row("/pay", "Noon", locked = true)
        val pass = Decision(Outcome.ALLOW, Reason.OK)
        val restricted = Decision(Outcome.HOLD, Reason.RESTRICTED)
        check(decideSync(Direction.OUT, evidence(listOf(a), a)) == pass)
        check(decideSync(Direction.IN, evidence(listOf(b, a.copy(url = "/open")), a)).reason == Reason.LABEL) // 19
        val hidden = row("#", "Dawn", locked = true)
        check(decideBackup(Direction.IN, evidence(listOf(row("#", "Noon")), hidden)) == restricted) // 20
        check(decideSync(Direction.OUT, evidence(listOf(a, b), b)) == restricted) // 21
        val ordinary = (1..14).map { row("/c/$it", "Chapter $it", it) }
        val shared = ordinary.take(2).map { it.copy(url = "/c/1", locked = true) }
        val tablet = shared + row("/c/3", "Chapter 3", 99) + ordinary[3]
        val allowed = ordinary.take(4).filter { decideSync(Direction.IN, evidence(tablet, it)) == pass }
        check(allowed == ordinary.slice(2..3)) // 22
        check(decideSync(Direction.OUT, evidence(ordinary, ordinary[0])) == pass)
        check(decideSync(Direction.OUT, evidence(shared, ordinary[0])) == restricted) // 23
        val whole = listOf(a, b) + ordinary.drop(2)
        check(whole.filter { decideSync(Direction.OUT, evidence(whole, it)) == pass } == ordinary.drop(2)) // 24
        for (isPrivate in listOf(false, true)) { // 25
            val field = evidence(emptyList(), hidden).copy(privateValue = isPrivate)
            check(decideBackup(Direction.IN, field) == restricted)
            val repeated = evidence(emptyList(), a).copy(privateValue = isPrivate, repeated = true)
            check(decideBackup(Direction.IN, repeated).reason == Reason.DUPLICATE)
        }
        val history = checkLinks(shared, emptyList(), Ledger()).onRefusal
        for (remaining in listOf(shared, shared.takeLast(1), emptyList())) {
            for (direction in Direction.entries) {
                check(decideSync(direction, evidence(remaining, shared.first(), history)) == restricted) // 26
            }
        }

        // 27–35. Event bindings and counts belong to the host. A surviving URL or unique
        // title never authorizes a move or an action on a formerly shared address.
        val gate = checkLinks(listOf(a, b), emptyList(), Ledger()).onRefusal
        for (label in listOf("Dawn", "Noon", "")) {
            val target = evidence(listOf(b), row("/pay", label), gate)
            check(decideSync(Direction.OUT, target) == restricted)
        }
        val next = listOf(a, b.copy(url = "/noon", locked = false))
        val proposal = Merge(listOf(0, 1), mapOf("/pay" to "/noon"))
        val split = planProtectedRefresh(listOf(a, b), next, checkLinks(listOf(a, b), next, gate), proposal)
        check(split.result.moves.isEmpty() && split.result.priors.all { it == null })
    }

    fun exchangeOrder() {
        val owner = evidence(listOf(dawn), noon)
        val empty = evidence(emptyList(), noon)
        val allow = Decision(Outcome.ALLOW, Reason.OK)
        val privateBackup = Decision(Outcome.PRIVATE_BACKUP, Reason.PRIVATE)
        for (direction in Direction.entries) {
            val incoming = direction == Direction.IN
            fun both(input: Evidence, reason: Reason, outcome: Outcome = Outcome.HOLD) {
                val expected = Decision(outcome, reason)
                check(decideBackup(direction, input) == expected)
                check(decideSync(direction, input) == expected)
            }
            both(owner.copy(valid = false, classified = false), Reason.INVALID, Outcome.REJECT)
            both(owner.copy(owner = null), Reason.INVALID, Outcome.REJECT)
            both(owner.copy(owner = rain), Reason.INVALID, Outcome.REJECT)
            both(owner.copy(owners = -1), Reason.INVALID, Outcome.REJECT)
            both(owner.copy(classified = false, url = "#"), Reason.UNCLASSIFIED)
            both(owner.copy(url = "  ", repeated = true), Reason.RESTRICTED)
            both(owner.copy(fact = Fact(permanent = Reason.SHARED, verifying = true)), Reason.RESTRICTED)
            both(owner.copy(fact = Fact(verifying = true), repeated = true), Reason.VERIFY)
            both(empty.copy(repeated = true), Reason.DUPLICATE)
            both(evidence(listOf(rain, rain), rain), Reason.DUPLICATE)
            check(decideSync(direction, empty) == Decision(Outcome.HOLD, Reason.NO_OWNER))
            check(decideBackup(direction, empty) == if (incoming) allow else Decision(Outcome.HOLD, Reason.NO_OWNER))
            val privateField = owner.copy(privateValue = true, offer = null)
            check(decideSync(direction, privateField) == Decision(Outcome.REJECT, Reason.PRIVATE))
            check(decideBackup(direction, privateField) == privateBackup)
            both(owner.copy(offer = null), Reason.OK, Outcome.ALLOW)
            both(owner.copy(offer = Label("Noon", 2.0)), Reason.OK, Outcome.ALLOW)
            both(owner.copy(offer = Label("Volume 3 Chapter 4: Dawn", 4.0)), Reason.OK, Outcome.ALLOW)
            both(owner.copy(offer = Label("Chapter 55", null)), Reason.OK, Outcome.ALLOW)
            both(owner.copy(offer = Label(null, null)), Reason.OK, Outcome.ALLOW)
            val ordinary = owner.copy(owner = dawn.copy(locked = false), fact = Fact())
            both(ordinary, Reason.OK, Outcome.ALLOW)
            val conflict = if (incoming) Decision(Outcome.HOLD, Reason.LABEL) else allow
            for (item in listOf(owner, owner.copy(offer = Label("Noon", null)),
                ordinary.copy(fact = Fact(doubted = true)), ordinary.copy(fact = Fact(everLocked = true)))) {
                check(decideSync(direction, item) == conflict && decideBackup(direction, item) == conflict)
            }
            check(decideBackup(direction, owner.copy(privateValue = true)) == if (incoming) conflict else privateBackup)
        }
        val long = dawn.copy(label = Label("A".repeat(500) + " 42", 1.0e10))
        val offer = long.copy(label = Label("A".repeat(500), null))
        check(decideSync(Direction.IN, evidence(listOf(long), offer)) == allow)
        check(decideBackup(Direction.IN, evidence(listOf(long), offer)).reason == Reason.LABEL)
    }

    // Count input visits instead of timing the machine. Exercise a long group with saved copies.
    fun growth() {
        fun visits(size: Int): Int {
            var reads = 0
            val before = object : AbstractList<Row>() {
                override val size = size
                override fun get(index: Int): Row {
                    reads++
                    return row("/pay", "Paid", index, true).copy(body = true)
                }
            }
            val next = before + row("/new", "New", size)
            val report = checkLinks(before, next, Ledger())
            val plan = planProtectedRefresh(before, next, report, Merge(before.indices.toList() + listOf(null)))
            check(plan.archive.size == size && plan.result.priors.all { it == null })
            return reads
        }
        val small = visits(500)
        check(visits(5000) < small * 15)
    }
}
