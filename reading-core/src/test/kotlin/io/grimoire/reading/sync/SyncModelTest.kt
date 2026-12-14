package io.grimoire.reading.sync

import org.junit.Assert.*
import org.junit.Test

class SyncModelTest {
    /** A value the service would refuse is refused where it is made, not when it is sent. */
    @Test fun valuesOutsideTheServicesRangesAreRefusedWhenMade() {
        val novel = SyncIds.novelId(1, "/n/1")
        val invalid = listOf<() -> Any>(
            { ChapterProgress(Double.NaN) }, { ChapterProgress(-0.01) }, { ChapterProgress(1.01) },
            { SyncEdit.PutNovel(novel, 1, "/n/1", rating = Choice.Set(0)) },
            { SyncEdit.PutNovel(novel, 1, "/n/1", rating = Choice.Set(11)) },
            { SyncEdit.PutCategory("cat_a", order = -1) }, { SyncEdit.PutCategory("cat_a", order = 10_001) },
        )
        for (make in invalid) {
            try { make(); fail("An invalid value was accepted") } catch (_: IllegalArgumentException) { }
        }
        ChapterProgress(0.0); ChapterProgress(1.0)
        SyncEdit.PutNovel(novel, 1, "/n/1", rating = Choice.Set(10))
        SyncEdit.PutNovel(novel, 1, "/n/1", rating = Choice.Clear)
        SyncEdit.PutCategory("cat_a", order = 10_000)
    }

    @Test fun anEditTargetsTheRecordItChanges() {
        val novel = SyncIds.novelId(1, "/n/1")
        assertEquals(RecordRef(RecordKind.NOVEL, novel), SyncEdit.PutNovel(novel, 1, "/n/1").target)
        assertEquals(RecordRef(RecordKind.CATEGORY, "cat_a"), SyncEdit.DeleteCategory("cat_a").target)
        assertEquals(SyncEdit.PutCategory("cat_a").target, SyncEdit.DeleteCategory("cat_a").target)
        val chapter = SyncIds.chapterId(novel, "/c/1")
        assertEquals(RecordRef(RecordKind.CHAPTER_STATE, chapter), SyncEdit.PutChapterState(chapter, novel, "/c/1").target)
    }
}
