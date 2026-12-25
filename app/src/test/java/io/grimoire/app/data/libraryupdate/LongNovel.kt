package io.grimoire.app.data.libraryupdate

import io.grimoire.api.model.novel.Chapter
import io.grimoire.app.data.local.entity.ChapterEntity

/**
 * A web novel of thousands of chapters as its website listed it over time, made up here in the
 * shape of a real one: in August 3,157 chapters, in December 3,278, each at another address. The
 * numbers run without a gap, and every chapter has a title of its own. Three details are real too:
 * some titles have no colon, one chapter got a new title, and one title states a wrong number.
 */
internal object LongNovel {
    const val AUGUST = 3_157
    const val DECEMBER = 3_278

    private val first = listOf(
        "Broken", "Silent", "Crimson", "Hollow", "Endless", "Burning", "Frozen", "Forgotten", "Golden", "Distant", "Hidden", "Sleeping",
        "Drowned", "Shattered", "Ancient", "Restless", "Pale", "Bitter", "Wandering", "Nameless", "Last", "First", "Waking", "Iron",
    )
    private val second = listOf(
        "Lighthouse", "Harbor", "Oath", "Garden", "Mirror", "Crown", "Bridge", "Lantern", "Storm", "Orchard", "Tower", "River", "Mask",
        "Feather", "Compass", "Winter", "Market", "Library", "Bell", "Desert", "Kingdom", "Letter", "Anchor", "Forest",
    )
    private val third = listOf("", " of Ash", " at Dusk", " Beyond the Wall", " in the Rain", " and Bone")

    fun title(number: Int): String {
        val n = number - 1
        return first[n % first.size] + " " + second[n / first.size % second.size] + third[n / (first.size * second.size) % third.size]
    }

    private fun slug(number: Int) = "chapter-$number-" + title(number).lowercase().replace(' ', '-')

    /** The list as the website had it in August. */
    fun august(count: Int = AUGUST): List<Chapter> = (1..count).map { n ->
        val name = when (n) {
            3_137 -> "Chapter 3137 Plains of Elysium"
            else -> if (n > 2_987 || n == 15) "Chapter $n ${title(n)}" else "Chapter $n: ${title(n)}"
        }
        Chapter(url = "/long-novel/${slug(n)}", name = name, chapterNumber = n.toFloat())
    }

    /** The complete list of today. Not one address is the one it had in August. */
    fun december(count: Int = DECEMBER): List<Chapter> = (1..count).map { n ->
        val name = when (n) {
            3_137 -> "Chapter 3137: Fields of Elysium"
            3_258 -> "Chapter 3358: ${title(n)}"
            else -> if (n in 2_988..3_156 || n == 15) "Chapter $n ${title(n)}" else "Chapter $n: ${title(n)}"
        }
        Chapter(url = "/titles/VYPG-long-novel/${n.toString(36)}x-${slug(n)}", name = name, chapterNumber = n.toFloat())
    }

    /** "C.12 Title", as the website wrote it before. */
    fun Chapter.olderSpelling() = copy(name = name.replace(Regex("^Chapter (\\d+):? "), "C.$1 "))

    fun List<Chapter>.saved(state: (ChapterEntity) -> ChapterEntity = { it }): List<ChapterEntity> = mapIndexed { i, c ->
        state(ChapterEntity(id = i + 1L, novelId = 1L, url = c.url, name = c.name, chapterNumber = c.chapterNumber, locked = c.locked))
    }
}
