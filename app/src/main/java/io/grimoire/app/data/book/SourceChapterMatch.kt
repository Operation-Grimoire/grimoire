package io.grimoire.app.data.book

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.reading.sync.SyncLimits
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

// Earlier versions gave the chapters of an EPUB from a source the addresses <novel>/0, <novel>/1 and so on, by their
// position in the file. Now an address names the file and the document in it. What this device has moves once to the
// addresses of the same chapters, also when it takes another edition. What is in doubt stays here and is not listed.

/** The position in an address `<novel>/<position>`, or null for any other address. */
internal fun sourceChapterPlace(novelUrl: String, url: String): Int? =
    if (url.startsWith("$novelUrl/")) url.substring(novelUrl.length + 1).takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() else null

/** Whether [url] is the address of a chapter by its EPUB file and its place in it. It never names another chapter. */
internal fun hasLastingAddress(url: String): Boolean = url.startsWith("epub:sha256:")

private const val ABSENT = "absent:"

/** The address of a chapter that the file here does not have. No device shares it, and it is never sent. */
internal fun absentChapterAddress(): String = ABSENT + UUID.randomUUID()

private const val OF_COMPUTER = ABSENT + "computer/"

/**
 * The same for a chapter that a backup of the computer has at the old number [place], in a book whose own numbers are not
 * known here yet. The file says which chapter that is ([computerChapterPlace]).
 */
internal fun computerChapterAddress(place: Int): String = "$OF_COMPUTER$place/${UUID.randomUUID()}"

/** The number the computer gave the chapter at [url], see [computerChapterAddress]. Null for any other address. */
internal fun computerChapterPlace(url: String): Int? =
    if (url.startsWith(OF_COMPUTER)) url.removePrefix(OF_COMPUTER).substringBefore('/').toIntOrNull() else null

internal fun isAbsentChapter(url: String): Boolean = url.startsWith(ABSENT)

/** The address of a chapter as sync may know it, or null when only this device knows the chapter. */
internal fun syncedChapterUrl(url: String?): String? = SyncLimits.url(url)?.takeUnless(::isAbsentChapter)

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun Int.isLetterOrMark(): Boolean = Character.isLetterOrDigit(this) || when (Character.getType(this).toByte()) {
    Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
    else -> false
}

private fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

/** Letters and digits only. Case, spaces and punctuation are what a corrected edition changes. */
private fun letters(texts: List<String>): String = buildString {
    for (text in texts) plain(text).codePoints().forEach { if (it.isLetterOrMark()) appendCodePoint(it) }
}

/** What a chapter's text is known by. Empty when it says no more than one of its [titles]. */
private fun textKey(texts: List<String>, titles: Collection<String>): String {
    val all = letters(texts)
    if (all.isEmpty() || titles.any { letters(listOf(it)) == all }) return ""
    return sha256(all.toByteArray())
}

/** What the text of a chapter with these [titles] is known by, now and as earlier versions made it. */
internal fun BookChapter.textKeys(titles: Collection<String>): List<String> =
    listOfNotNull(textKeyOf(novelPages(), titles), earlier?.let { textKey(it.pages.filterNotNull(), titles) }).filter { it.isNotEmpty() }

internal fun textKeyOf(pages: List<NovelPage>, titles: Collection<String>): String =
    textKey(pages.mapNotNull { (it.content as? PageContent.Text)?.text }, titles)

/** The same for the hashes of its pictures, in their order. Empty when there are none. */
internal fun pictureKey(hashes: List<String>): String = if (hashes.isEmpty()) "" else sha256(hashes.joinToString("\n").toByteArray())

private fun BookChapter.pictureKey(): String = pictureKey(pages.mapNotNull { (it as? BookPage.Image)?.hash })

/** A whole title for comparing, with one space between its words. */
private fun titleKey(title: String): String = buildString {
    var gap = false
    plain(title).codePoints().forEach {
        if (it.isLetterOrMark()) {
            if (gap && isNotEmpty()) append(' ')
            gap = false
            appendCodePoint(it)
        } else gap = true
    }
}

private val NUMBER_WORDS = (
    "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen " +
        "eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred first second third fourth fifth " +
        "sixth seventh eighth ninth tenth eleventh twelfth last"
    ).split(' ').toSet()
private val ROMAN = Regex("(?=.)m{0,3}(cm|cd|d?c{0,3})(xc|xl|l?x{0,3})(ix|iv|v?i{0,3})")
private val DIGITS = Regex("\\p{Nd}+(st|nd|rd|th)?")
private val HAN_NUMBER = Regex("(?<=^[第제])[零〇一二三四五六七八九十百千两兩]+")
private const val COUNT = "#"

/** [key] with a mark for every number in it, or null when it has none. */
private fun template(key: String): String? {
    val words = key.split(' ').map { word ->
        if (word in NUMBER_WORDS || ROMAN.matches(word)) COUNT else word.replace(HAN_NUMBER, COUNT).replace(DIGITS, COUNT)
    }
    return words.joinToString(" ").takeIf { COUNT in it }
}

/** "3", "Chapter 3", "第三章": nothing but a number, and what is counted. */
private fun String.onlyCounts(): Boolean {
    val named = split(' ').map { it.replace(COUNT, "") }.filter { it.isNotEmpty() }
    if (named.isEmpty()) return true
    // Without spaces between words, a name stands in the same word as the number.
    return named.size == 1 && !(Character.isIdeographic(named[0].codePointAt(0)) && named[0].length > 2)
}

/** The titles that only count: every chapter gets another one as soon as a chapter comes before it. */
private fun counting(keys: Set<String>): Set<String> {
    val templates = keys.mapNotNull { key -> template(key)?.let { key to it } }
    val shared = templates.groupingBy { it.second }.eachCount()
    return templates.filter { (_, template) -> template.onlyCounts() || shared.getValue(template) > 1 }.mapTo(HashSet()) { it.first }
}

/** Every title a chapter has here, one on each line. */
internal fun joinTitles(titles: List<String>): String =
    titles.map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")

internal fun splitTitles(titles: String): List<String> = titles.split('\n').filter { it.isNotEmpty() }

/** Whether a record of sync with the title [title] is of a chapter with these [titles]. Sync cuts a long title. */
internal fun isTitleOf(titles: List<String>, title: String): Boolean {
    val wanted = SyncLimits.chapterTitle(title)
    return titles.any { SyncLimits.chapterTitle(it) == wanted }
}

/** Which of the chapters with these [titles] a record with the title [title] names: the only one, by more than a number. */
internal fun chapterNamed(titles: List<List<String>>, title: String): Int? {
    if (titleKey(title) in counting((titles.flatten() + title).mapTo(HashSet(), ::titleKey))) return null
    return titles.indices.filter { isTitleOf(titles[it], title) }.singleOrNull()
}

private const val PART = " · "

/**
 * The same for a chapter an earlier version stored. It called some chapters by another rule: the heading was
 * in the text, or the name of the part was not in front.
 */
internal fun isEarlierTitleOf(name: String, pages: List<NovelPage>?, title: String): Boolean {
    val wanted = SyncLimits.chapterTitle(title) ?: return false
    if (SyncLimits.chapterTitle(name.substringAfterLast(PART)) == SyncLimits.chapterTitle(wanted.substringAfterLast(PART))) return true
    return pages.orEmpty().any { page -> (page.content as? PageContent.Text)?.text?.let(SyncLimits::chapterTitle) == wanted }
}

/** What [chapter] is known by once its text is gone. Its pictures were read when they were stored. */
internal fun sourceChapterIdentity(row: Long, chapter: BookChapter, titles: List<String>, others: String) = SourceChapterEntity(
    row, textKeyOf(chapter.novelPages(), titles), chapter.pictureKey(), joinTitles(titles), listed = true, others,
)

/** A chapter known here. */
private class Known(val row: ChapterEntity, identity: SourceChapterEntity?, novelUrl: String) {
    val place = sourceChapterPlace(novelUrl, row.url) ?: (row.chapterNumber.toInt() - 1).takeIf { it >= 0 && !isAbsentChapter(row.url) }
    val listed = identity?.listed != false && place != null
    val text = identity?.text.orEmpty()
    val pictures = identity?.pictures.orEmpty()
    val titles = (splitTitles(identity?.titles.orEmpty()) + row.name).map(::titleKey).filter { it.isNotEmpty() }.toSet()
}

/** Of rows with the same proof one that is listed is meant: the others are what an earlier edition left. */
private fun List<Known>.meant(): List<Known> = filter { it.listed }.ifEmpty { this }

/**
 * Finds the [rows] this device has of a source EPUB in a file, which may be another edition. The answer has the row of
 * each of its [chapters] that has one, by its place there. Rows it does not name are in doubt or no longer in the file.
 * [titles] has every title a chapter has in the file, and [taken] the places of those whose row is known already.
 *
 * A chapter is the same one when it has the same text (by letters and digits, or by its pictures when the letters
 * do not tell), or a title that only it has. The same text outweighs a title. When no chapter was found at
 * another position and every title is still where it was, the file counts as the same list, perhaps corrected and
 * longer: then a chapter stays where it is, also when its title only counts.
 */
internal fun matchEdition(
    novelUrl: String, rows: List<ChapterEntity>, identities: Map<Long, SourceChapterEntity>, chapters: List<BookChapter>,
    titles: List<List<String>>, taken: Map<Int, ChapterEntity> = emptyMap(),
): Map<Int, ChapterEntity> {
    if (rows.isEmpty()) return emptyMap()
    fun known(row: ChapterEntity) = Known(row, identities[row.id], novelUrl)
    return SameChapters(rows.map(::known), titles, chapters, taken.mapValues { known(it.value) }).find().mapValues { it.value.row }
}

private class SameChapters(
    private val known: List<Known>, names: List<List<String>>, private val chapters: List<BookChapter>, private val taken: Map<Int, Known>,
) {
    private val titles = names.map { list -> list.map(::titleKey).filter { it.isNotEmpty() }.toSet() }
    private val texts = chapters.mapIndexed { index, chapter -> textKeyOf(chapter.novelPages(), names[index]) }
    private val earlier = chapters.mapIndexed { index, chapter -> chapter.earlier?.let { textKey(it.pages.filterNotNull(), names[index]) }.orEmpty() }
    private val pictures = HashMap<Int, String>()
    private val found = HashMap<Int, Known>()
    private val places = HashMap<Known, Int>()

    fun find(): Map<Int, Known> {
        for ((index, chapter) in taken) same(chapter, index)
        byText(texts)
        byText(earlier)
        byPictures()
        byTitle()
        whereTheyWere()
        return found - taken.keys
    }

    /** For titles that say nothing by themselves. */
    private fun whereTheyWere() {
        val listed = known.filter { it.listed }
        if (listed.any { chapter -> places[chapter].let { it != null && it != chapter.place } }) return
        val fitting = listed.filter { chapter -> titles.getOrNull(chapter.place!!)?.any(chapter.titles::contains) == true }
        // When a chapter is gone or got another name, only what stands before one that was found where it was.
        val end = if (listed.all { it in places || it in fitting }) Int.MAX_VALUE else listed.filter { it in places }.maxOfOrNull { it.place!! } ?: 0
        for (chapter in fitting) if (chapter.place!! < end) same(chapter, chapter.place)
    }

    private fun same(chapter: Known, index: Int) {
        if (chapter in places || index in found) return
        found[index] = chapter
        places[chapter] = index
    }

    // Pictures are read from the file only when nothing else tells two chapters apart.
    private fun picturesOf(index: Int): String = pictures.getOrPut(index) { chapters[index].pictureKey() }

    private fun byText(keys: List<String>) {
        val here = known.filter { it.text.isNotEmpty() && it !in places }.groupBy { it.text }
        val there = keys.indices.filter { keys[it].isNotEmpty() && it !in found }.groupBy { keys[it] }
        for ((key, indices) in there) {
            val same = here[key]?.meant() ?: continue
            if (same.size == 1 && indices.size == 1) same(same.single(), indices.single())
            else byPictures(same, indices, alike = true)
        }
    }

    private fun byPictures() = byPictures(
        known.filter { it.text.isEmpty() && it.pictures.isNotEmpty() && it !in places },
        chapters.indices.filter { texts[it].isEmpty() && it !in found }, alike = false,
    )

    /** With [alike] the letters of all of them are the same. */
    private fun byPictures(same: List<Known>, indices: List<Int>, alike: Boolean) {
        if (same.isEmpty()) return
        val here = same.groupBy { it.pictures }
        val there = indices.groupBy(::picturesOf)
        for ((key, group) in here) {
            if (key.isEmpty() && !alike) continue
            val rows = group.meant()
            val at = there[key] ?: continue
            // The very same chapter several times: any of them is the same text, so they keep their order.
            if (rows.size == at.size && (rows.size == 1 || rows.all { it.listed })) {
                rows.sortedBy { it.place }.zip(at).forEach { (chapter, index) -> same(chapter, index) }
            }
        }
    }

    private fun byTitle() {
        val here = HashMap<String, MutableList<Known>>()
        for (chapter in known) for (title in chapter.titles) here.getOrPut(title) { ArrayList(1) } += chapter
        val there = HashMap<String, MutableList<Int>>()
        titles.forEachIndexed { index, all -> for (title in all) there.getOrPut(title) { ArrayList(1) } += index }

        val counting = counting(here.keys) + counting(there.keys)
        // A chapter known by its text has another title now, and its old one went to another chapter: these titles
        // count too, in words this app does not know as numbers.
        val movedOn = HashSet<String>()
        for ((chapter, index) in places) for (title in chapter.titles) {
            if (title !in titles[index] && there[title]?.any { it != index } == true) movedOn += title.ends()
        }
        val claims = HashMap<Known, Int>()
        val doubt = HashSet<Known>()
        val claimed = HashMap<Int, Known>()
        for ((title, indices) in there) {
            if (title in counting || title.ends().any { it in movedOn }) continue
            val index = indices.singleOrNull() ?: continue
            val chapter = here[title]?.meant()?.singleOrNull() ?: continue
            if (chapter in places) continue
            if (index in found) { doubt += chapter; continue }
            val before = claims.put(chapter, index)
            if (before != null && before != index) doubt += chapter
            val other = claimed.put(index, chapter)
            if (other != null && other !== chapter) { doubt += chapter; doubt += other }
        }
        for ((chapter, index) in claims) if (chapter !in doubt) same(chapter, index)
    }

    /** The first word of a title of several, and the last. */
    private fun String.ends(): List<String> = split(' ').let { words ->
        if (words.size < 2) listOf(this) else listOf("${words.first()} ", " ${words.last()}")
    }
}
