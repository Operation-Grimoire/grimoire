package io.grimoire.app.data.book

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** An EPUB with these chapters, title to text. The same chapters give the same bytes on every device. */
internal fun epubEdition(vararg chapters: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
    ZipOutputStream(out).use { zip ->
        fun entry(path: String, content: String) {
            zip.putNextEntry(ZipEntry(path).apply { time = 0 })
            zip.write(content.toByteArray())
            zip.closeEntry()
        }
        entry("META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>")
        entry(
            "content.opf",
            "<package><metadata><title>The Lantern Keeper</title><creator>Nora Bell</creator></metadata><manifest>" +
                "<item id=\"nav\" href=\"nav.xhtml\" properties=\"nav\"/>" +
                chapters.indices.joinToString("") { "<item id=\"c$it\" href=\"c$it.xhtml\"/>" } + "</manifest><spine>" +
                chapters.indices.joinToString("") { "<itemref idref=\"c$it\"/>" } + "</spine></package>",
        )
        entry("nav.xhtml", "<nav epub:type=\"toc\">" + chapters.withIndex().joinToString("") { (i, c) -> "<a href=\"c$i.xhtml\">${c.first}</a>" } + "</nav>")
        chapters.forEachIndexed { i, (title, text) ->
            entry("c$i.xhtml", "<html><body><h1>$title</h1>" + text.split('\n').joinToString("") { "<p>$it</p>" } + "</body></html>")
        }
    }
}.toByteArray()
