package io.grimoire.app.data.libraryupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryUpdateProgressTest {
    @Test fun anUpdateThatHasNotCountedYetHasNoFraction() {
        val progress = libraryUpdateProgress(done = 0, total = 0, title = null)
        assertNull(progress.fraction)
        assertNull(progress.novelTitle)
    }

    @Test fun progressStaysWithinItsTotalAndABlankTitleIsNone() {
        assertEquals(LibraryUpdateProgress(3, 12, "One"), libraryUpdateProgress(3, 12, "One"))
        assertEquals(0.25f, libraryUpdateProgress(3, 12, "One").fraction!!, 0f)
        assertEquals(LibraryUpdateProgress(12, 12, null), libraryUpdateProgress(13, 12, " "))
    }

    @Test fun anUpdateThatWaitsForAnotherDoesNotHideItsProgress() {
        val waiting = libraryUpdateProgress(done = 0, total = 0, title = null)
        val scheduled = libraryUpdateProgress(done = 23, total = 40, title = "One")
        assertEquals(scheduled, shownProgress(listOf(waiting, scheduled)))
        assertEquals(scheduled, shownProgress(listOf(scheduled, waiting)))
        assertEquals(waiting, shownProgress(listOf(waiting)))
        assertNull(shownProgress(emptyList()))
    }
}
