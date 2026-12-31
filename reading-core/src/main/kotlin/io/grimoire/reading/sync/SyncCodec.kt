package io.grimoire.reading.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// How SqlSyncStore writes stamps and queued edits as text. A key that is absent is
// a null field. Text that does not read as written is refused with
// IllegalArgumentException and never read as something else. That includes a key, a
// type or a format number this version does not know.

private const val FORMAT = 1

fun encodeHlc(hlc: Hlc): String = "${hlc.wallMillis}:${hlc.counter}:${hlc.deviceId}"

fun decodeHlc(text: String): Hlc {
    val parts = text.split(':', limit = 3)
    require(parts.size == 3) { "Not a stamp" }
    return Hlc(requireNotNull(parts[0].toLongOrNull()), requireNotNull(parts[1].toIntOrNull()), parts[2])
}

/** A PIN hash as "algorithm:iterations:salt:verifier". Base64url has no colon. */
internal fun encodePin(pin: HiddenPinHash): String = "${pin.algorithm}:${pin.iterations}:${pin.salt}:${pin.verifier}"

internal fun decodePin(text: String): HiddenPinHash {
    val parts = text.split(':')
    require(parts.size == 4) { "Not a PIN hash" }
    return HiddenPinHash(parts[0], requireNotNull(parts[1].toIntOrNull()) { "Not a PIN hash" }, parts[2], parts[3])
}

/** Active feature names as sorted comma-separated text, or null when none are active. */
internal fun encodeFeatures(features: SyncFeatures): String? = buildList {
    if (features.actions) add("actions")
    if (features.blocks) add("blocks")
    if (features.chapterMarks) add("chapterMarks")
    if (features.extensions) add("extensions")
    if (features.pushCursor) add("pushCursor")
    if (features.sourceBookFiles) add("sourceBookFiles")
}.takeIf { it.isNotEmpty() }?.joinToString(",")

/** Decodes [encodeFeatures]; unknown feature names from a later version are ignored. */
internal fun decodeFeatures(text: String?): SyncFeatures {
    if (text.isNullOrEmpty()) return SyncFeatures()
    val names = text.split(',').toSet()
    return SyncFeatures(
        chapterMarks = "chapterMarks" in names,
        pushCursor = "pushCursor" in names,
        blocks = "blocks" in names,
        actions = "actions" in names,
        extensions = "extensions" in names,
        sourceBookFiles = "sourceBookFiles" in names,
    )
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
            edit.file?.let {
                group("file") {
                    put("sha256", it.sha256); put("size", it.size); put("format", it.format); put("mediaType", it.mediaType)
                    text("name", it.fileName)
                }
            }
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
            chapterLabel(edit.chapterTitle, edit.chapterNumber)
        }
        is SyncEdit.PutResume -> {
            put("type", "resume")
            put("id", edit.novelId)
            put("chapter", edit.chapterId)
            text("anchor", edit.anchor)
            chapterLabel(edit.chapterTitle, edit.chapterNumber)
            if (edit.knownRead) put("knownRead", true)
        }
        is SyncEdit.PutChapterMarks -> {
            put("type", "chapterMarks")
            put("novel", edit.novelId)
            put("read", edit.read)
            put("cause", edit.cause.name)
            if (edit.read) edit.firstReadAt?.let { put("firstReadAt", it) }
            putJsonArray("chapters") {
                for (chapter in edit.chapters) {
                    add(
                        buildJsonObject {
                            put("url", chapter.chapterUrl)
                            chapterLabel(chapter.chapterTitle, chapter.chapterNumber)
                        },
                    )
                }
            }
        }
        is SyncEdit.PutRepo -> {
            put("type", "repo")
            put("id", edit.repoId)
            edit.added?.let { put("added", it) }
            text("name", edit.name)
            edit.android?.let { group("android") { put("url", it.indexUrl) } }
            edit.desktop?.let {
                group("desktop") {
                    put("url", it.indexUrl)
                    text("key", it.publicKey)
                }
            }
            put("onlyIfMissing", edit.onlyIfMissing)
        }
        is SyncEdit.PutSource -> {
            put("type", "source")
            put("id", edit.sourceId)
            put("pkg", edit.packageName)
            put("installed", edit.installed)
            text("repo", edit.repoId)
            text("name", edit.name)
            text("lang", edit.lang)
            put("onlyIfMissing", edit.onlyIfMissing)
        }
    }
}.toString()

internal fun decodeEdit(text: String): SyncEdit = try {
    readEdit(text)
} catch (_: IllegalArgumentException) {
    // JSON exceptions include input fragments and may include a complete repository address.
    throw IllegalArgumentException("Unreadable queued edit")
}

private fun readEdit(text: String): SyncEdit {
    val json = Json.parseToJsonElement(text) as? JsonObject ?: unreadable("root")
    require(json.required("format").int() == FORMAT) { "A queued edit in a format this version does not read" }
    return when (val type = json.required("type").string()) {
        "novel" -> SyncEdit.PutNovel(
            novelId = json.edit("id", "source", "url", "membership", "snapshot", "overrides", "category", "rating", "file")
                .required("id").string(),
            sourceId = json.required("source").long(),
            novelUrl = json.required("url").string(),
            membership = json.group("membership", "inLibrary", "base")?.let {
                Membership(it.required("inLibrary").flag(), it.required("base").long())
            },
            snapshot = json.group("snapshot", "title", "author", "cover", "sourceName")?.let {
                NovelSnapshot(it.required("title").string(), it.text("author"), it.text("cover"), it.text("sourceName"))
            },
            overrides = json.group("overrides", "title", "author")?.let { NovelOverrides(it.text("title"), it.text("author")) },
            category = json.choice("category") { it.string() },
            rating = json.choice("rating") { it.int() },
            file = json.group("file", "sha256", "size", "format", "mediaType", "name")?.let {
                NovelFile(
                    it.required("sha256").string(), it.required("size").long(), it.required("format").string(),
                    it.required("mediaType").string(), it.text("name"),
                )
            },
        )
        "category" -> SyncEdit.PutCategory(
            categoryId = json.edit("id", "name", "order", "hidden").required("id").string(),
            name = json.text("name"),
            order = json["order"]?.int(),
            hidden = json["hidden"]?.flag(),
        )
        "deleteCategory" -> SyncEdit.DeleteCategory(json.edit("id").required("id").string())
        "chapter" -> SyncEdit.PutChapterState(
            chapterId = json.edit("id", "novel", "url", "read", "firstReadAt", "progress", "chapterTitle", "chapterNumber")
                .required("id").string(),
            novelId = json.required("novel").string(),
            chapterUrl = json.required("url").string(),
            read = json.group("read", "value", "cause")?.let {
                ReadIntent(it.required("value").flag(), ReadCause.valueOf(it.required("cause").string()))
            },
            firstReadAt = json["firstReadAt"]?.long(),
            progress = json.group("progress", "fraction", "anchor")?.let {
                ChapterProgress(it.required("fraction").double(), it.text("anchor"))
            },
            chapterTitle = json.text("chapterTitle"),
            chapterNumber = json["chapterNumber"]?.double(),
        )
        "resume" -> SyncEdit.PutResume(
            novelId = json.edit("id", "chapter", "anchor", "chapterTitle", "chapterNumber", "knownRead").required("id").string(),
            chapterId = json.required("chapter").string(),
            anchor = json.text("anchor"),
            chapterTitle = json.text("chapterTitle"),
            chapterNumber = json["chapterNumber"]?.double(),
            knownRead = json["knownRead"]?.flag() == true,
        )
        "chapterMarks" -> SyncEdit.PutChapterMarks(
            novelId = json.edit("novel", "read", "cause", "firstReadAt", "chapters").required("novel").string(),
            read = json.required("read").flag(),
            cause = ReadCause.valueOf(json.required("cause").string()),
            firstReadAt = json["firstReadAt"]?.long(),
            chapters = (json.required("chapters") as? JsonArray ?: unreadable("chapters")).map { element ->
                val obj = (element as? JsonObject ?: unreadable("chapter entry")).only("url", "chapterTitle", "chapterNumber")
                ChapterMark(
                    chapterUrl = obj.required("url").string(),
                    chapterTitle = obj.text("chapterTitle"),
                    chapterNumber = obj["chapterNumber"]?.double(),
                )
            },
        )
        "repo" -> SyncEdit.PutRepo(
            repoId = json.edit("id", "added", "name", "android", "desktop", "onlyIfMissing").required("id").string(),
            added = json["added"]?.flag(),
            name = json.text("name"),
            android = json.group("android", "url")?.let { AndroidRepoTarget(it.required("url").string()) },
            desktop = json.group("desktop", "url", "key")?.let { DesktopRepoTarget(it.required("url").string(), it.text("key")) },
            onlyIfMissing = json.required("onlyIfMissing").flag(),
        )
        "source" -> SyncEdit.PutSource(
            sourceId = json.edit("id", "pkg", "installed", "repo", "name", "lang", "onlyIfMissing").required("id").string(),
            packageName = json.required("pkg").string(),
            installed = json.required("installed").flag(),
            repoId = json.text("repo"),
            name = json.text("name"),
            lang = json.text("lang"),
            onlyIfMissing = json.required("onlyIfMissing").flag(),
        )
        else -> throw IllegalArgumentException("A queued edit of a type this version does not read: $type")
    }
}

private fun JsonObjectBuilder.group(name: String, fields: JsonObjectBuilder.() -> Unit) = put(name, buildJsonObject(fields))

private fun JsonObjectBuilder.text(name: String, value: String?) {
    if (value != null) put(name, value)
}

/**
 * A chapter's label, as the queue and the service both write it. One value the service
 * does not take would cost it the whole push, so such a value is left out here.
 */
internal fun JsonObjectBuilder.chapterLabel(title: String?, number: Double?) {
    SyncLimits.chapterTitle(title)?.let { put("chapterTitle", it) }
    SyncLimits.chapterNumber(number)?.let { put("chapterNumber", it) }
}

/** A choice is `{"set": value}`, or `{}` to clear. */
private fun <T> JsonObjectBuilder.choice(name: String, choice: Choice<T>, value: (T) -> JsonElement) = group(name) {
    if (choice is Choice.Set) put("set", value(choice.value))
}

private fun unreadable(what: Any?): Nothing = throw IllegalArgumentException("Not what a queued edit holds: $what")

private fun JsonObject.required(name: String): JsonElement = get(name) ?: unreadable("no \"$name\"")

private fun JsonObject.text(name: String): String? = get(name)?.string()

/**
 * Refuses a key this version does not write. Read without it, the edit would go to
 * the service with part of the change missing.
 */
private fun JsonObject.only(vararg names: String): JsonObject {
    (keys - names.toSet()).firstOrNull()?.let { unreadable("\"$it\"") }
    return this
}

/** The keys of an edit: the two every edit has, and its own. */
private fun JsonObject.edit(vararg names: String): JsonObject = only("format", "type", *names)

private fun JsonObject.group(name: String, vararg fields: String): JsonObject? =
    get(name)?.let { (it as? JsonObject ?: unreadable("\"$name\"")).only(*fields) }

private fun <T> JsonObject.choice(name: String, value: (JsonElement) -> T): Choice<T>? {
    val group = get(name)?.let { it as? JsonObject ?: unreadable("\"$name\"") } ?: return null
    return when (group.keys) {
        emptySet<String>() -> Choice.Clear
        setOf("set") -> Choice.Set(value(group.getValue("set")))
        else -> unreadable("\"$name\"")
    }
}

/** Text, and not a number or a null that happens to print as text. */
private fun JsonElement.string(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: unreadable("string")

/** A number or a flag as JSON writes one, not as text. */
private fun JsonElement.plain(): JsonPrimitive =
    (this as? JsonPrimitive)?.takeUnless { it.isString || it is JsonNull } ?: unreadable("value")

private fun JsonElement.int(): Int = plain().intOrNull ?: unreadable("int")

private fun JsonElement.long(): Long = plain().longOrNull ?: unreadable("long")

private fun JsonElement.double(): Double = plain().doubleOrNull ?: unreadable("double")

private fun JsonElement.flag(): Boolean = plain().booleanOrNull ?: unreadable("boolean")

/** Private storage for one deferred chapter edit. Never serialize a token or a queue position. */
fun QueuedEdit.encodeHeldChapter(): String {
    require(batch == null && batchStart == 0 && batchSize == 0)
    require(edit is SyncEdit.PutChapterState || edit is SyncEdit.PutResume ||
        (edit is SyncEdit.PutChapterMarks && edit.chapters.size == 1))
    return buildJsonObject {
        put("edit", encodeEdit(edit))
        put("stamp", encodeHlc(hlc))
        notBefore?.let { put("after", encodeHlc(it)) }
        queuedWallMillis?.let { put("wall", it.toString()) }
        rejection?.let { put("rejection", it.name) }
        rejectionDetail?.let { put("detail", it) }
        rejectionQuotaCode?.let { put("quota", it) }
        if (fallback) put("fallback", "yes")
        requestEpoch?.let { put("epoch", it) }
        unchangedIndices?.let { put("mask", it) }
    }.toString()
}

fun decodeHeldChapter(payload: String): QueuedEdit {
    val data = Json.parseToJsonElement(payload) as JsonObject
    return QueuedEdit(
        position = 0,
        edit = decodeEdit(requireNotNull(data.text("edit"))),
        hlc = decodeHlc(requireNotNull(data.text("stamp"))),
        notBefore = data.text("after")?.let(::decodeHlc),
        queuedWallMillis = data.text("wall")?.toLong(),
        rejection = data.text("rejection")?.let(Rejection::valueOf),
        rejectionDetail = data.text("detail"),
        rejectionQuotaCode = data.text("quota"),
        fallback = data.text("fallback") == "yes",
        requestEpoch = data.text("epoch"),
        unchangedIndices = data.text("mask"),
    )
}
