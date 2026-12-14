package io.grimoire.reading.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncCodecTest {
    private val novel = SyncIds.novelId(7, "/n/1")
    private val chapter = SyncIds.chapterId(novel, "/c/1")

    @Test fun everyEditReadsBackAsItWasWritten() {
        val edits = listOf(
            SyncEdit.PutNovel(novel, 7, "/n/1"),
            SyncEdit.PutNovel(
                novel, 7, "/n/1", Membership(true, 3), NovelSnapshot("Title", "Author", "https://cover", "Source"),
                NovelOverrides("Mine", null), Choice.Set("category"), Choice.Set(10),
            ),
            SyncEdit.PutNovel(
                novel, -7, "/n/\"quoted\" \\ é \n", Membership(false, 0), NovelSnapshot("Title"),
                NovelOverrides(), Choice.Clear, Choice.Clear,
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
        )
        for (edit in edits) assertEquals(edit, decodeEdit(encodeEdit(edit)))
    }

    @Test fun aStampReadsBackAsItWasWritten() {
        for (hlc in listOf(Hlc(0, 0, ""), Hlc(1_700_000_000_000, Hlc.MAX_COUNTER, SyncIds.newDeviceId(java.util.Random(1))), Hlc(1, 2, "a:b"))) {
            assertEquals(hlc, decodeHlc(encodeHlc(hlc)))
        }
    }

    @Test fun textThisVersionCannotReadIsRefused() {
        val written = encodeEdit(SyncEdit.DeleteCategory("category"))
        assertTrue("\"format\":1" in written)
        for (text in listOf(written.replace("\"format\":1", "\"format\":2"), written.replace("deleteCategory", "merge"), "{}", "1:2")) {
            try {
                if (text == "1:2") decodeHlc(text) else decodeEdit(text)
                fail("Read $text")
            } catch (expected: RuntimeException) {
            }
        }
    }
}
