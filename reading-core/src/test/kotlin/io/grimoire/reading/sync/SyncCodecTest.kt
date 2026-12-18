package io.grimoire.reading.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncCodecTest {
    private val novel = SyncIds.novelId(7, "/n/1")
    private val chapter = SyncIds.chapterId(novel, "/c/1")

    private val edits = listOf(
        SyncEdit.PutNovel(novel, 7, "/n/1"),
        SyncEdit.PutNovel(
            novel, 7, "/n/1", Membership(true, 3), NovelSnapshot("Title", "Author", "https://cover", "Source"),
            NovelOverrides("Mine", null), Choice.Set("category"), Choice.Set(10),
        ),
        SyncEdit.PutNovel(
            novel, -7, "/n/\"quoted\" \\ é \n", Membership(false, 0), NovelSnapshot("Title"),
            NovelOverrides(), Choice.Clear, Choice.Clear,
        ),
        SyncEdit.PutNovel(
            SyncIds.novelId(-1, "txt:sha256:${"a".repeat(64)}"), -1, "txt:sha256:${"a".repeat(64)}",
            Membership(true, 0), file = NovelFile("a".repeat(64), 100_000_000, "txt", "text/plain", "Book \"1\".txt"),
        ),
        SyncEdit.PutNovel(
            SyncIds.novelId(-1, "epub:sha256:${"b".repeat(64)}"), -1, "epub:sha256:${"b".repeat(64)}",
            file = NovelFile("b".repeat(64), 1, "epub", "application/epub+zip"),
        ),
        SyncEdit.PutCategory("category"),
        SyncEdit.PutCategory("category", "Fantasy", 10_000, true),
        SyncEdit.PutCategory("category", order = 0, hidden = false),
        SyncEdit.DeleteCategory("category"),
        SyncEdit.PutChapterState(chapter, novel, "/c/1"),
        SyncEdit.PutChapterState(
            chapter, novel, "/c/1", ReadIntent(true, ReadCause.AUTOMATIC), 1_700_000_000_000, ChapterProgress(0.1, "p3"),
        ),
        SyncEdit.PutChapterState(chapter, novel, "/c/1", ReadIntent(false, ReadCause.BULK), progress = ChapterProgress(1.0)),
        SyncEdit.PutChapterState(
            chapter, novel, "/c/1", ReadIntent(true, ReadCause.EXPLICIT), chapterTitle = "第1章 \"One\"", chapterNumber = 12.5,
        ),
        // A label by itself, and half of one.
        SyncEdit.PutChapterState(chapter, novel, "/c/1", chapterTitle = "One", chapterNumber = 0.0),
        SyncEdit.PutChapterState(chapter, novel, "/c/1", chapterTitle = "One"),
        SyncEdit.PutChapterState(chapter, novel, "/c/1", chapterNumber = 1_000_000_000.0),
        SyncEdit.PutResume(novel, chapter),
        SyncEdit.PutResume(novel, chapter, "p3", "One", 1.0),
    )

    @Test fun everyEditReadsBackAsItWasWritten() {
        for (edit in edits) assertEquals(edit, decodeEdit(encodeEdit(edit)))
    }

    @Test fun aKeyThisVersionDoesNotWriteIsRefused() {
        // Read without it, the edit would be sent with part of the change missing.
        fun JsonObject.with(key: String) = JsonObject(this + (key to JsonPrimitive(1)))
        for (edit in edits) {
            val written = Json.parseToJsonElement(encodeEdit(edit)).jsonObject
            assertEquals(edit, decodeEdit(written.toString()))
            refused(written.with("later").toString(), ::decodeEdit)
            for ((name, group) in written) {
                if (group !is JsonObject) continue
                // "format" and "type" are keys of an edit, not of a group in it.
                for (key in listOf("later", "format", "type")) {
                    refused(JsonObject(written + (name to group.with(key))).toString(), ::decodeEdit)
                }
            }
        }
        val named = encodeEdit(SyncEdit.PutCategory("category", order = 3))
        refused(named.replace("\"order\"", "\"ordr\""), ::decodeEdit)
    }

    @Test fun anEditQueuedBeforeLabelsReadsWithNone() {
        val written = """{"format":1,"type":"chapter","id":"$chapter","novel":"$novel","url":"/c/1","read":{"value":true,"cause":"BULK"}}"""
        val edit = SyncEdit.PutChapterState(chapter, novel, "/c/1", ReadIntent(true, ReadCause.BULK))
        assertEquals(edit, decodeEdit(written))
        assertEquals(written, encodeEdit(edit))
    }

    @Test fun aLabelIsWrittenOnlyAsTheServiceTakesIt() {
        val bad = SyncEdit.PutChapterState(chapter, novel, "/c/1", chapterTitle = " \n", chapterNumber = -1.0)
        assertEquals(SyncEdit.PutChapterState(chapter, novel, "/c/1"), decodeEdit(encodeEdit(bad)))
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, 1_000_000_000.5)) {
            val written = encodeEdit(SyncEdit.PutResume(novel, chapter, chapterTitle = " One ", chapterNumber = number))
            assertEquals(SyncEdit.PutResume(novel, chapter, chapterTitle = "One"), decodeEdit(written))
        }
    }

    @Test fun aLabelOfAnotherTypeIsRefused() {
        val written = encodeEdit(SyncEdit.PutResume(novel, chapter, "p3", "One", 1.5))
        assertEquals(
            """{"format":1,"type":"resume","id":"$novel","chapter":"$chapter","anchor":"p3","chapterTitle":"One","chapterNumber":1.5}""",
            written,
        )
        refused(written.replace("\"One\"", "7"), ::decodeEdit)
        refused(written.replace("1.5", "\"1.5\""), ::decodeEdit)
        refused(written.replace("1.5", "null"), ::decodeEdit)
    }

    @Test fun aCauseThisVersionDoesNotKnowIsRefused() {
        val written = encodeEdit(SyncEdit.PutChapterState(chapter, novel, "/c/1", ReadIntent(true, ReadCause.AUTOMATIC)))
        assertTrue("\"cause\":\"AUTOMATIC\"" in written)
        refused(written.replace("\"cause\":\"AUTOMATIC\"", "\"cause\":\"LATER\""), ::decodeEdit)
    }

    @Test fun aStampReadsBackAsItWasWritten() {
        for (hlc in listOf(Hlc(0, 0, ""), Hlc(1_700_000_000_000, Hlc.MAX_COUNTER, SyncIds.newDeviceId(java.util.Random(1))), Hlc(1, 2, "a:b"))) {
            assertEquals(hlc, decodeHlc(encodeHlc(hlc)))
        }
    }

    private fun refused(what: String, read: (String) -> Any) {
        try {
            read(what)
            fail("Read $what")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test fun anEditThisVersionCannotReadIsRefused() {
        val written = encodeEdit(SyncEdit.PutCategory("category", "Fantasy", 3, true))
        assertEquals("""{"format":1,"type":"category","id":"category","name":"Fantasy","order":3,"hidden":true}""", written)
        val changed = listOf(
            // A format or a type from another version.
            "\"format\":1" to "\"format\":2",
            "\"type\":\"category\"" to "\"type\":\"merge\"",
            // A field that is missing, or is not what was written.
            "\"id\":\"category\"," to "",
            "\"id\":\"category\"" to "\"id\":7",
            "\"name\":\"Fantasy\"" to "\"name\":null",
            "\"order\":3" to "\"order\":\"3\"",
            "\"order\":3" to "\"order\":true",
            "\"hidden\":true" to "\"hidden\":1",
        )
        for ((old, new) in changed) {
            assertTrue(old in written)
            refused(written.replace(old, new), ::decodeEdit)
        }
        for (text in listOf("{}", "[]", "7", "not json")) refused(text, ::decodeEdit)
    }

    @Test fun aChoiceIsSetOrClearedAndNothingElse() {
        val novel = SyncEdit.PutNovel(novel, 7, "/n/1", category = Choice.Clear, rating = Choice.Set(7))
        val written = encodeEdit(novel)
        assertTrue("\"category\":{}" in written && "\"rating\":{\"set\":7}" in written)
        for ((old, new) in listOf(
            "\"category\":{}" to "\"category\":{\"unset\":true}",
            "\"category\":{}" to "\"category\":null",
            "\"rating\":{\"set\":7}" to "\"rating\":{\"set\":7,\"more\":1}",
            "\"rating\":{\"set\":7}" to "\"rating\":{\"set\":\"7\"}",
            "\"rating\":{\"set\":7}" to "\"rating\":7",
        )) refused(written.replace(old, new), ::decodeEdit)
    }

    @Test fun textThatIsNotAStampIsRefused() {
        for (text in listOf("1:2", "x:1:device", "1:x:device", "1:70000:device", "-1:0:device", "")) refused(text, ::decodeHlc)
    }
}
