package io.grimoire.app.ui.screen.settings

import io.grimoire.app.R
import io.grimoire.app.auth.account.AccountInfo
import io.grimoire.app.auth.account.AccountState
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.preferences.ReaderFont
import io.grimoire.app.data.schedule.ScheduleUnit
import io.grimoire.app.data.sync.SyncStatus
import io.grimoire.app.util.AppLocale
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SyncReport
import io.grimoire.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHomeValuesTest {
    private fun text(id: Int, vararg args: Any) = ValueText.Resource(id, args.toList())
    private fun named(name: Int, value: ValueText) = text(R.string.settings_value_named, text(name), value)
    private val signedIn = AccountState.SignedIn(AccountInfo("sub", "a@example.com", null))

    @Test fun theAccountRowIsBlankOnlyWhileTheSignInIsRead() {
        assertNull(accountValue(AccountSyncState()))
        assertEquals(HomeValue(text(R.string.settings_value_signed_out)), accountValue(AccountSyncState(AccountState.SignedOut)))
        assertEquals(
            HomeValue(text(R.string.account_signed_in)),
            accountValue(AccountSyncState(signedIn, SyncStatus.Synced(SyncReport(), at = 5, next = 10))),
        )
    }

    @Test fun anAccountProblemIsShortToSeeAndFullToHear() {
        fun failed(failure: RemoteFailure?, quota: String? = null) = accountValue(
            AccountSyncState(signedIn, SyncStatus.Failed(failure, "message", at = 1, next = null, quotaCode = quota)),
        )
        val attention = text(R.string.settings_value_needs_attention)

        assertEquals(
            HomeValue(text(R.string.settings_value_signed_out), text(R.string.settings_account_expired), isError = true),
            accountValue(AccountSyncState(AccountState.Expired)),
        )
        assertEquals(HomeValue(text(R.string.settings_value_sync_failed), isError = true), failed(null))
        assertEquals(
            HomeValue(text(R.string.sync_status_paused), isError = true),
            failed(RemoteFailure.QUOTA_EXCEEDED, quota = "devices"),
        )
        assertEquals(
            HomeValue(attention, text(R.string.sync_quota_novels), isError = true),
            failed(RemoteFailure.QUOTA_EXCEEDED, quota = "novels"),
        )
        assertEquals(
            HomeValue(attention, text(R.string.sync_status_rejected, 2), isError = true),
            accountValue(AccountSyncState(signedIn, SyncStatus.Synced(SyncReport(rejected = 2), at = 5, next = 10))),
        )
        assertEquals(
            HomeValue(attention, text(R.string.account_restore_failed_title), isError = true),
            accountValue(AccountSyncState(restoreFailed = true)),
        )
        assertEquals(
            HomeValue(attention, text(R.string.account_library_choice_title), isError = true),
            accountValue(AccountSyncState(signedIn, libraryChoice = true)),
        )
    }

    @Test fun aScheduleSaysHowOftenItRunsOrOff() {
        val twelveHours = ValueText.Count(R.plurals.schedule_hours, 12)
        assertEquals(
            HomeValue(twelveHours, spoken = text(R.string.schedule_runs_every, twelveHours)),
            scheduleValue(Schedule(enabled = true, count = 12, unit = ScheduleUnit.HOURS)),
        )
        assertEquals(
            ValueText.Count(R.plurals.schedule_days, 1),
            scheduleValue(Schedule(enabled = true, count = 1, unit = ScheduleUnit.DAYS)).text,
        )
        assertEquals(
            ValueText.Count(R.plurals.schedule_weeks, 2),
            scheduleValue(Schedule(enabled = true, count = 2, unit = ScheduleUnit.WEEKS)).text,
        )
        val off = scheduleValue(Schedule(enabled = false, count = 12, unit = ScheduleUnit.HOURS))
        assertEquals(HomeValue(text(R.string.settings_value_off)), off)
        assertFalse(off.isError)
    }

    @Test fun aValueOfOneSettingIsSpokenWithItsName() {
        val dark = ValueText.Theme(ThemeMode.DARK)
        assertEquals(HomeValue(dark, named(R.string.appearance_theme, dark)), themeValue(ThemeMode.DARK))

        val grid = text(R.string.settings_display_grid)
        assertEquals(HomeValue(grid, named(R.string.settings_display_mode, grid)), libraryLayoutValue(LibraryDisplayMode.GRID))
        assertEquals(text(R.string.settings_display_list), libraryLayoutValue(LibraryDisplayMode.LIST).text)

        val serif = text(R.string.settings_value_font, ValueText.Font(ReaderFont.SERIF), 18)
        assertEquals(HomeValue(serif, named(R.string.reader_font, serif)), readerValue(ReaderFont.SERIF, 18))
    }

    @Test fun theAppLanguageHasItsOwnNameUnlessItFollowsTheSystem() {
        assertEquals(ValueText.Literal("Deutsch"), appLanguageValue("de").text)
        assertEquals(text(R.string.language_option_system), appLanguageValue(AppLocale.SYSTEM).text)
        assertEquals(ValueText.Literal("eo"), appLanguageValue("eo").text)
    }

    @Test fun readAloudIsOnOrOffAndStorageIsItsSize() {
        assertEquals(text(R.string.settings_value_on), onOffValue(true).text)
        assertEquals(text(R.string.settings_value_off), onOffValue(false).text)
        assertEquals(HomeValue(ValueText.Literal("1.9 MB"), text(R.string.data_usage_description, "1.9 MB")), storageValue("1.9 MB"))
        assertTrue(listOf(onOffValue(true), storageValue("0 B")).none { it.isError })
    }
}
