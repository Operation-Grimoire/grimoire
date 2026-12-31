package io.grimoire.reading.epub

import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncLimits
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.EOFException
import java.io.File
import java.util.zip.ZipException

/** The app that numbered the chapters of a source EPUB. Android and Desktop did it differently. */
enum class NumberingApp {
    PHONE, COMPUTER;

    companion object {
        /** The app a backup is from, by its `appVersionName`, or null when it does not say. */
        fun ofBackup(appVersionName: String?): NumberingApp? =
            if (appVersionName.isNullOrBlank()) null else if (appVersionName.startsWith("desktop-")) COMPUTER else PHONE

        fun of(platform: SyncDevice.Platform?): NumberingApp? = platform?.let { if (it == SyncDevice.Platform.ANDROID) PHONE else COMPUTER }
    }
}

/** What stood under one old number: the [file] in the archive, and every title the app gave it, the first one first. */
data class NumberedEpubChapter(val file: String, val titles: List<String>)

/** The chapters of a source EPUB as versions before the shared list numbered them, from 0. */
object NumberedEpubLists {
    /**
     * The list [app] made of [file], or null when it did not take the file. A single damaged entry is enough for that,
     * if the app read it. Fails when the file cannot be read now.
     */
    fun of(file: File, app: NumberingApp): List<NumberedEpubChapter>? = try {
        EpubArchive(file).use { if (app == NumberingApp.PHONE) numberedPhoneList(it) else numberedComputerList(it) }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: ZipException) {
        null
    } catch (_: EOFException) {
        null
    }
}

/**
 * What the old numbers `<novel>/<n>` of a source EPUB mean. An app saves this with the book ([encode]) when it
 * gives the chapters their lasting addresses, because older versions, accounts and backups go on using the
 * numbers, also when the file is gone.
 */
class EpubNumbers private constructor(private val lists: List<Numbered>) {
    /** One old number: the titles it had, and the address of its chapter now, or null when that page is no chapter. */
    data class Number(val titles: List<String>, val address: String?) {
        internal fun isNamed(title: String) = titles.any { SyncLimits.chapterTitle(it) == title }
    }

    private class Numbered(val app: NumberingApp, val numbers: List<Number>?) {
        fun isIn(other: Numbered): Boolean = app == other.app && numbers?.size == other.numbers?.size &&
            numbers.orEmpty().zip(other.numbers.orEmpty()).all { (old, new) -> old.titles == new.titles && (old.address == null || old.address == new.address) }
    }

    /** The numbers [app] gave, or null when it did not take the file. Those of the edition taken last. */
    fun of(app: NumberingApp): List<Number>? = lists.lastOrNull { it.app == app }?.numbers

    /**
     * The address of the chapter that a record under the old [number] with [title] is about, or null when that is
     * in doubt or no chapter now. [writer] is the app that made the record, or null when that is not known.
     *
     * Without a writer both lists are asked, and those count whose title fits. When they mean two chapters it is
     * in doubt. An app that did not take this file may have numbered another one: then only a title that the
     * list has once is trusted.
     */
    fun chapterAt(number: Int, title: String?, writer: NumberingApp? = null): String? {
        val asked = lists.filter { writer == null || it.app == writer }
        val named = SyncLimits.chapterTitle(title)
        val meant = when {
            named == null -> asked.map { it.numbers?.getOrNull(number) ?: return null }
            asked.any { it.numbers == null } -> asked.mapNotNull { list -> list.numbers?.singleOrNull { it.isNamed(named) }?.takeIf { it === list.numbers.getOrNull(number) } }
            else -> asked.mapNotNull { list -> list.numbers?.getOrNull(number)?.takeIf { it.isNamed(named) } }
        }
        return meant.map { it.address }.distinct().singleOrNull()
    }

    /**
     * Whether a mark that is stored on a device of [app] under the old [number], and came from an unknown device,
     * may have been meant for another chapter: the other app had another one there with the same title.
     */
    fun isDoubtful(app: NumberingApp, number: Int): Boolean {
        val own = of(app)?.getOrNull(number) ?: return true
        val titles = own.titles.mapNotNullTo(HashSet(), SyncLimits::chapterTitle)
        fun Number.alike() = titles.any(::isNamed)
        return lists.any { list ->
            when {
                list.app == app -> false
                list.numbers == null -> of(app).orEmpty().count { it.alike() } > 1
                else -> list.numbers.getOrNull(number)?.let { it.alike() && it.address != own.address } == true
            }
        }
    }

    /** The old number whose sync id is [chapterId], in the book [novelId] with the address [novelUrl]. */
    fun numberOf(chapterId: String, novelId: String, novelUrl: String): Int? =
        (0 until (lists.maxOfOrNull { it.numbers?.size ?: 0 } ?: 0)).firstOrNull { SyncIds.chapterId(novelId, "$novelUrl/$it") == chapterId }

    /**
     * After the device took another edition: [address] gives where a chapter of the old one is now, or null
     * when it has none there. The numbers of both editions are kept, because a record does not say which it meant.
     * A list that says nothing else than the one of [edition] is not kept twice, as when an edition comes back.
     */
    fun followedBy(edition: EpubNumbers, address: (String) -> String?): EpubNumbers {
        val moved = lists.map { list -> Numbered(list.app, list.numbers?.map { it.copy(address = it.address?.let(address)) }) }
        return EpubNumbers(moved.filterNot { old -> edition.lists.any(old::isIn) } + edition.lists)
    }

    /** The form an app saves. */
    fun encode(): String {
        val addresses = lists.flatMap { it.numbers.orEmpty() }.mapNotNull { it.address }.distinct()
        val places = addresses.withIndex().associate { (index, address) -> address to index }
        val start = addresses.reduceOrNull { all, next -> all.commonPrefixWith(next) }.orEmpty()
        return buildJsonObject {
            put("version", VERSION)
            put("start", start)
            putJsonArray("chapters") { addresses.forEach { add(it.substring(start.length)) } }
            putJsonArray("lists") {
                lists.forEach { list ->
                    addJsonObject {
                        put("app", if (list.app == NumberingApp.PHONE) "phone" else "computer")
                        put("numbers", list.numbers?.let { numbers ->
                            buildJsonArray {
                                numbers.forEach { number ->
                                    addJsonObject {
                                        putJsonArray("titles") { number.titles.forEach { add(it) } }
                                        number.address?.let { put("chapter", places.getValue(it)) }
                                    }
                                }
                            }
                        } ?: JsonNull)
                    }
                }
            }
        }.toString()
    }

    companion object {
        private const val VERSION = 1

        /**
         * The numbers both apps gave the chapters of the EPUB [file]. [chapters] has the lasting address of every
         * chapter by its document in the archive ([EpubChapter.file]).
         */
        fun of(file: File, chapters: Map<String, String>): EpubNumbers = EpubNumbers(
            NumberingApp.entries.map { app ->
                Numbered(app, NumberedEpubLists.of(file, app)?.map { old ->
                    Number(old.titles.mapNotNull(SyncLimits::chapterTitle).distinct(), chapters[old.file])
                })
            },
        )

        /** What [encode] wrote, or null for a text this version does not know. */
        fun decode(text: String): EpubNumbers? = try {
            val saved = Json.parseToJsonElement(text).jsonObject
            if (saved.getValue("version").jsonPrimitive.int != VERSION) null else {
                val start = saved.getValue("start").jsonPrimitive.content
                val chapters = saved.getValue("chapters").jsonArray.map { start + it.jsonPrimitive.content }
                EpubNumbers(saved.getValue("lists").jsonArray.map { it.jsonObject }.map { list ->
                    val app = when (list.getValue("app").jsonPrimitive.content) {
                        "phone" -> NumberingApp.PHONE
                        "computer" -> NumberingApp.COMPUTER
                        else -> return null
                    }
                    Numbered(app, (list.getValue("numbers") as? JsonArray)?.map { it.jsonObject.number(chapters) })
                })
            }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NoSuchElementException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }

        private fun JsonObject.number(chapters: List<String>) =
            Number(getValue("titles").jsonArray.map { it.jsonPrimitive.content }, get("chapter")?.let { chapters[it.jsonPrimitive.int] })
    }
}
