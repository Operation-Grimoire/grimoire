package io.grimoire.app.data.backup

import android.content.res.Configuration
import io.grimoire.app.testing.AndroidJvmTest
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoredCountsTest : AndroidJvmTest() {
    @Test fun onlyReviewCopiesNeedDirectionsToTheBookPage() {
        val resources = context.resources
        val hint = "On the book page, open “Saved chapters to review”."
        assertEquals("Restored 1 novel, 2 chapters\nEntries set aside for review: 3. $hint",
            resources.restoredCounts(1, 2, 3))
        val short = "Incomplete backup saved. Some entries (3) stayed on this device."
        assertEquals(short, resources.incompleteSummary("incomplete:3"))
        assertEquals("$short $hint", resources.incompleteSummary("incomplete:3:review"))
        assertEquals("$short Your last complete backup is safe. $hint",
            resources.incompleteSummary("incomplete:3:review", keptComplete = true))
    }

    @Test fun restoredNovelsAndChaptersChooseTheirOwnPluralForms() {
        fun display(tag: String, novels: Int, chapters: Int): String {
            val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            return context.createConfigurationContext(config).resources.restoredCounts(novels, chapters)
        }
        assertEquals("Restored 1 novel, 2 chapters", display("en", 1, 2))
        assertEquals("Restored 2 novels, 1 chapter", display("en", 2, 1))
        assertTrue(display("fr", 1, 1).endsWith("1 chapitre"))
        assertTrue(display("ru", 5, 2).endsWith("5 новелл, 2 главы"))
    }
}
