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
}
