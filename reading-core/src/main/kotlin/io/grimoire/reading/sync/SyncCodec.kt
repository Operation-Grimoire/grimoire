package io.grimoire.reading.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

// How SqlSyncStore writes stamps and queued edits as text. A key that is absent is
// a null field. The format number changes when an old reader would misread the text.

private const val FORMAT = 1

internal fun encodeHlc(hlc: Hlc): String = "${hlc.wallMillis}:${hlc.counter}:${hlc.deviceId}"

internal fun decodeHlc(text: String): Hlc {
    val parts = text.split(':', limit = 3)
    require(parts.size == 3) { "Not a stamp: $text" }
    return Hlc(parts[0].toLong(), parts[1].toInt(), parts[2])
}

internal fun encodeEdit(edit: SyncEdit): String = buildJsonObject {
    put("format", FORMAT)
    when (edit) {
        is SyncEdit.PutNovel -> {
            put("type", "novel")
            put("id", edit.novelId)
            put("source", edit.sourceId)
            put("url", edit.novelUrl)
            edit.membership?.let { group("membership") { put("inLibrary", it.inLibrary); put("base", it.baseRevision) } }
            edit.snapshot?.let {
                group("snapshot") {
                    put("title", it.title)
                    text("author", it.author); text("cover", it.coverUrl); text("sourceName", it.sourceName)
                }
            }
            edit.overrides?.let { group("overrides") { text("title", it.title); text("author", it.author) } }
            edit.category?.let { choice("category", it) { value -> JsonPrimitive(value) } }
            edit.rating?.let { choice("rating", it) { value -> JsonPrimitive(value) } }
        }
        is SyncEdit.PutCategory -> {
            put("type", "category")
            put("id", edit.categoryId)
            text("name", edit.name)
            edit.order?.let { put("order", it) }
            edit.hidden?.let { put("hidden", it) }
        }
        is SyncEdit.DeleteCategory -> {
            put("type", "deleteCategory")
            put("id", edit.categoryId)
        }
        is SyncEdit.PutChapterState -> {
            put("type", "chapter")
            put("id", edit.chapterId)
            put("novel", edit.novelId)
            put("url", edit.chapterUrl)
            edit.read?.let { group("read") { put("value", it.read); put("cause", it.cause.name) } }
            edit.firstReadAt?.let { put("firstReadAt", it) }
            edit.progress?.let { group("progress") { put("fraction", it.fraction); text("anchor", it.anchor) } }
        }
    }
}.toString()

internal fun decodeEdit(text: String): SyncEdit {
    val json = Json.parseToJsonElement(text).jsonObject
    require(json.getValue("format").jsonPrimitive.int == FORMAT) { "A queued edit in a format this version does not read" }
    return when (val type = json.string("type")) {
        "novel" -> SyncEdit.PutNovel(
            novelId = json.string("id"),
            sourceId = json.getValue("source").jsonPrimitive.long,
            novelUrl = json.string("url"),
            membership = json.group("membership")?.let {
                Membership(it.getValue("inLibrary").jsonPrimitive.boolean, it.getValue("base").jsonPrimitive.long)
            },
            snapshot = json.group("snapshot")?.let {
                NovelSnapshot(it.string("title"), it.text("author"), it.text("cover"), it.text("sourceName"))
            },
            overrides = json.group("overrides")?.let { NovelOverrides(it.text("title"), it.text("author")) },
            category = json.choice("category") { it.jsonPrimitive.content },
            rating = json.choice("rating") { it.jsonPrimitive.int },
        )
        "category" -> SyncEdit.PutCategory(
            categoryId = json.string("id"),
            name = json.text("name"),
            order = json["order"]?.jsonPrimitive?.int,
            hidden = json["hidden"]?.jsonPrimitive?.boolean,
        )
        "deleteCategory" -> SyncEdit.DeleteCategory(json.string("id"))
        "chapter" -> SyncEdit.PutChapterState(
            chapterId = json.string("id"),
            novelId = json.string("novel"),
            chapterUrl = json.string("url"),
            read = json.group("read")?.let {
                ReadIntent(it.getValue("value").jsonPrimitive.boolean, ReadCause.valueOf(it.string("cause")))
            },
            firstReadAt = json["firstReadAt"]?.jsonPrimitive?.long,
            progress = json.group("progress")?.let {
                ChapterProgress(it.getValue("fraction").jsonPrimitive.double, it.text("anchor"))
            },
        )
        else -> throw IllegalArgumentException("A queued edit of a type this version does not read: $type")
    }
}

private fun JsonObjectBuilder.group(name: String, fields: JsonObjectBuilder.() -> Unit) = put(name, buildJsonObject(fields))

private fun JsonObjectBuilder.text(name: String, value: String?) {
    if (value != null) put(name, value)
}

private fun <T> JsonObjectBuilder.choice(name: String, choice: Choice<T>, value: (T) -> JsonElement) = group(name) {
    if (choice is Choice.Set) put("set", value(choice.value))
}

private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

private fun JsonObject.text(name: String): String? = get(name)?.jsonPrimitive?.content

private fun JsonObject.group(name: String): JsonObject? = get(name)?.jsonObject

private fun <T> JsonObject.choice(name: String, value: (JsonElement) -> T): Choice<T>? {
    val group = group(name) ?: return null
    return group["set"]?.let { Choice.Set(value(it)) } ?: Choice.Clear
}
