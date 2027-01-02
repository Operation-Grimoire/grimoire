package io.grimoire.app.util

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import org.jsoup.Jsoup

/**
 * Flat accessors bridging the API's sealed [PageContent] back to the plain
 * fields the app's reader / downloader / TTS pipeline consume. A text page
 * yields its text (empty for image/separator pages); [formattedText] is the
 * optional constrained-HTML payload; [imageUrl] and [isSeparator] expose the
 * other two variants.
 */
val NovelPage.text: String get() = (content as? PageContent.Text)?.text ?: ""
val NovelPage.formattedText: String? get() = (content as? PageContent.Text)?.html
val NovelPage.imageUrl: String? get() = (content as? PageContent.Image)?.url
val NovelPage.isSeparator: Boolean get() = content is PageContent.Separator

/** Presentation only. Keep the stored plain text for anchors and synced letter counts. */
internal fun NovelPage.readableText(): String = text.ifBlank {
    formattedText?.takeIf { it.isNotBlank() }?.let { Jsoup.parseBodyFragment(it).text() }.orEmpty()
}

/** One item below the chapter title, in the same order for the screen and Listen. */
internal fun NovelPage.isReaderItem(prose: String = readableText()): Boolean =
    prose.isNotBlank() || imageUrl != null || isSeparator
