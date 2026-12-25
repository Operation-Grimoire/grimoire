package io.grimoire.app.data.epub

import io.grimoire.app.data.book.EarlierText
import org.jsoup.nodes.Element

/**
 * What versions up to 1.0.6 made of a document: the text of these elements only, and that of one inside
 * another again. Books in the library were stored this way, and a saved place is a number of one of these
 * pages. [place] gives the page an element's content begins at now, or null when it is left out.
 * What is in [known] too is not kept in memory a second time.
 */
internal fun earlierText(
    title: String,
    body: Element,
    known: Map<String, String> = emptyMap(),
    hasImage: (Element) -> Boolean,
    place: (Element) -> Int?,
): EarlierText? {
    val pages = ArrayList<Pair<Element?, String?>>()
    // Of these it read nothing; the rest that is hidden it showed.
    val copy = body.clone().also { it.select("script, style").remove() }
    val selector = "p, h1, h2, h3, h4, h5, h6, blockquote, li, img, image"
    // The copy has the same elements in the same order, so the originals name the places.
    body.select(selector).zip(copy.select(selector)).forEach { (element, read) ->
        val address = when (element.tagName().substringAfterLast(':').lowercase()) {
            "img" -> listOf("src", "data-src", "data-original")
            "image" -> listOf("xlink:href", "href")
            else -> null
        }
        if (address == null) read.text().trim().takeIf { it.isNotEmpty() }?.let { pages += element to (known[it] ?: it) }
        else if (address.any(element::hasAttr) && hasImage(element)) pages += element to null
    }
    if (pages.none { it.second != null }) {
        copy.wholeText().split("\n").map { it.trim() }.filter { it.isNotEmpty() }.forEach { pages += null to it }
    }
    if (pages.isEmpty()) return null
    var at = 0
    return EarlierText(title, pages.map { it.second }, pages.map { (element, _) -> (element?.let(place) ?: at).also { at = it } })
}
