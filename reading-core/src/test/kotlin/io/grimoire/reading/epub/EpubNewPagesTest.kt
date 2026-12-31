package io.grimoire.reading.epub

import org.junit.Assert.assertEquals
import org.junit.Test

class EpubNewPagesTest {
    /** `R` and `u` are chapters from before, read and unread; `n` is a new page. A new page that counts as read becomes `N`. */
    private fun moved(book: String): String {
        val read = book.indices.toList().newPagesRead { mapOf('R' to true, 'u' to false)[book[it]] }.toSet()
        return book.mapIndexed { at, page -> if (at in read) 'N' else page }.joinToString("")
    }

    @Test fun `a finished book stays finished`() {
        assertEquals("NRRNRN", moved("nRRnRn"))
        assertEquals("NNRNN", moved("nnRnn"))
    }

    @Test fun `a book read up to a chapter has no unread page before it`() {
        assertEquals("NRNRnuun", moved("nRnRnuun"))
        assertEquals("NNRRnnuu", moved("nnRRnnuu"))
    }

    @Test fun `the next chapter decides and not the one before`() {
        assertEquals("uNNRnu", moved("unnRnu"))
        assertEquals("RnuNRN", moved("RnunRn"))
        assertEquals("the last one before it, when none follows", "Runn", moved("Runn"))
    }

    @Test fun `an unread book stays unread`() {
        assertEquals("nunun", moved("nunun"))
        assertEquals("nnn", moved("nnn"))
        assertEquals("", moved(""))
    }
}
