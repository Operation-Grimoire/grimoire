package io.grimoire.reading.epub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One book of `epub-chapters.json`, which is in the reading-core jar for every app to check (docs/epub-chapters.md). */
class EpubTestBook(
    val name: String,
    private val files: Map<String, ByteArray>,
    private val archive: ByteArray?,
    /** Address in the book and title of each chapter, or null for a file that no app takes. */
    val chapters: List<Pair<String, String>>?,
    val oldNumbersPhone: List<Old>?,
    val oldNumbersComputer: List<Old>?,
) {
    /** What an old number was: the file in the archive, its titles, and the address of that chapter now. */
    data class Old(val file: String, val titles: List<String>, val address: String?)

    fun write(to: File): File = to.also {
        if (archive != null) return@also it.writeBytes(archive)
        ZipOutputStream(it.outputStream()).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    companion object {
        const val RESOURCE = "/io/grimoire/reading/epub/epub-chapters.json"

        fun all(): List<EpubTestBook> {
            val text = checkNotNull(EpubBook::class.java.getResourceAsStream(RESOURCE)).use { it.reader().readText() }
            return Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }.map { book ->
                EpubTestBook(
                    book.string("name")!!,
                    book["files"]?.jsonObject.orEmpty().mapValues { it.value.bytes() },
                    book.string("archive")?.let { Base64.getDecoder().decode(it) },
                    book.list("chapters") { it.string("address")!! to it.string("title")!! },
                    book.list("oldNumbersPhone", ::old),
                    book.list("oldNumbersComputer", ::old),
                )
            }
        }

        private fun old(json: JsonObject) =
            Old(json.string("file")!!, json.getValue("titles").jsonArray.map { it.jsonPrimitive.content }, json.string("address"))

        /** A string; or `base64`; or a `text` with spaces after it up to the size `paddedTo`. */
        private fun JsonElement.bytes(): ByteArray = when (this) {
            is JsonPrimitive -> content.toByteArray()
            else -> jsonObject.string("base64")?.let { Base64.getDecoder().decode(it) }
                ?: jsonObject.string("text")!!.toByteArray().let { text ->
                    text.copyOf(jsonObject.getValue("paddedTo").jsonPrimitive.int).also { it.fill(' '.code.toByte(), text.size) }
                }
        }

        private fun JsonObject.string(name: String): String? = get(name)?.jsonPrimitive?.contentOrNull
        private fun <T> JsonObject.list(name: String, read: (JsonObject) -> T): List<T>? = (get(name) as? JsonArray)?.map { read(it.jsonObject) }
    }
}
