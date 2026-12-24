package io.grimoire.app.ui.screen.more

import io.grimoire.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MoreTilesTest {
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 9)

    private fun at(day: LocalDate, hour: Int, minute: Int = 0) =
        LocalDateTime.of(day.year, day.month, day.dayOfMonth, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun history(time: Long?) = historyStatus(time, today, zone)

    @Test fun updatesCountNewChapters() {
        assertEquals(TileStatus.Count(R.plurals.more_updates_new, 10, R.plurals.more_updates_summary), updatesStatus(10))
        assertNull(updatesStatus(0))
    }

    @Test fun historyNamesTodayAndYesterdayByCalendarDay() {
        assertEquals(TileStatus.Words(R.string.more_history_today), history(at(today, 0)))
        // The clocks went forward that night, so yesterday had 23 hours.
        assertEquals(TileStatus.Words(R.string.more_history_yesterday), history(at(today.minusDays(1), 23, 59)))
        assertEquals(TileStatus.Words(R.string.more_history_yesterday), history(at(today.minusDays(1), 0)))
    }

    @Test fun olderHistoryGivesItsDate() {
        val time = at(today.minusDays(2), 23, 59)
        assertEquals(TileStatus.ReadOn(time), history(time))
    }

    @Test fun historyIsBlankWhenEmptyAndTodayWhenTheClockWentBack() {
        assertNull(history(null))
        assertEquals(TileStatus.Words(R.string.more_history_today), history(at(today.plusDays(3), 12)))
    }

    @Test fun downloadsShowWhatIsRunningBeforeWhatIsSaved() {
        assertEquals(TileStatus.Count(R.plurals.downloads_count_downloading, 3), downloadsStatus(downloading = 3, downloaded = 214))
        assertEquals(TileStatus.Count(R.plurals.history_chapter_count, 214), downloadsStatus(downloading = 0, downloaded = 214))
        assertNull(downloadsStatus(downloading = 0, downloaded = 0))
    }

    @Test fun statisticsCountThisWeek() {
        assertEquals(TileStatus.Count(R.plurals.more_statistics_week, 21, R.plurals.more_statistics_week_spoken), statisticsStatus(21))
        assertNull(statisticsStatus(0))
    }
}
