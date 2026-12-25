package io.grimoire.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class DayNameTest {
    private val today = LocalDate.of(2026, 12, 24)
    private fun ago(days: Long, today: LocalDate = this.today) = dayName(today.minusDays(days), today)

    @Test
    fun `the past week goes by weekday and what is older by date`() {
        assertEquals(DayName.TODAY, ago(0))
        assertEquals(DayName.YESTERDAY, ago(1))
        assertEquals(DayName.WEEKDAY, ago(2))
        assertEquals(DayName.WEEKDAY, ago(6))
        // The same weekday as today, which could be taken for today.
        assertEquals(DayName.DATE, ago(7))
    }

    @Test
    fun `only another year is named`() {
        assertEquals(DayName.DATE, dayName(LocalDate.of(2026, 1, 1), today))
        assertEquals(DayName.DATE_WITH_YEAR, dayName(LocalDate.of(2025, 12, 31), today))
    }

    @Test
    fun `days around new year keep their short names`() {
        val newYear = LocalDate.of(2027, 1, 1)
        assertEquals(DayName.YESTERDAY, ago(1, newYear))
        assertEquals(DayName.WEEKDAY, ago(5, newYear))
        assertEquals(DayName.DATE_WITH_YEAR, ago(7, newYear))
    }

    @Test
    fun `a day to come, from a clock that was changed, is a date`() {
        assertEquals(DayName.DATE, ago(-1))
    }

    @Test
    fun `weekdays format as localized names in every supported language`() {
        val locales = listOf(
            "en", "in", "de", "es", "fr", "it", "pl", "pt-BR", "vi", "tr",
            "ru", "uk", "ar", "hi", "th", "ja", "ko", "zh", "zh-TW",
        )
        val monday = LocalDate.of(2026, 12, 21)
        for (tag in locales) {
            val locale = Locale.forLanguageTag(tag)
            for (offset in 0L..6L) {
                val label = formatWeekday(monday.plusDays(offset), locale)
                assertTrue("Expected letters for $tag +$offset, got '$label'", label.any(Char::isLetter))
                assertTrue("Expected no digits for $tag +$offset, got '$label'", label.none(Char::isDigit))
            }
        }
        assertEquals("Monday", formatWeekday(monday, Locale.ENGLISH))
        assertEquals("Lunes", formatWeekday(monday, Locale.forLanguageTag("es")))
        assertEquals("Montag", formatWeekday(monday, Locale.GERMAN))
        assertEquals("Понедельник", formatWeekday(monday, Locale.forLanguageTag("ru")))
    }
}
