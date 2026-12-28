package io.grimoire.app.ui.screen.settings

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.grimoire.app.R
import io.grimoire.app.data.preferences.LibraryDisplayMode
import io.grimoire.app.data.preferences.ReaderFont
import io.grimoire.app.data.schedule.ScheduleUnit
import io.grimoire.app.auth.account.AccountSyncState
import io.grimoire.app.ui.screen.settings.account.AccountRowLine
import io.grimoire.app.ui.screen.settings.account.SyncLine
import io.grimoire.app.ui.screen.settings.account.accountRowLine
import io.grimoire.app.ui.screen.settings.account.syncLineOf
import io.grimoire.app.util.AppLocale
import io.grimoire.ui.component.localizedDisplayName
import io.grimoire.ui.reader.localizedDisplayName
import io.grimoire.ui.theme.ThemeMode

/** Text that is put into words only on the screen, so what a row says can be decided without one. */
internal sealed interface ValueText {
    data class Literal(val text: String) : ValueText
    data class Resource(@param:StringRes val id: Int, val args: List<Any> = emptyList()) : ValueText
    data class Count(@param:PluralsRes val id: Int, val count: Int) : ValueText
    data class Theme(val mode: ThemeMode) : ValueText
    data class Font(val font: ReaderFont) : ValueText
}

/** An argument may be a [ValueText] itself. */
private fun text(@StringRes id: Int, vararg args: Any) = ValueText.Resource(id, args.toList())

@Composable
internal fun ValueText.asString(): String = when (this) {
    is ValueText.Literal -> text
    is ValueText.Resource -> {
        val words = args.map { if (it is ValueText) it.asString() else it }
        stringResource(id, *words.toTypedArray())
    }
    is ValueText.Count -> pluralStringResource(id, count, count)
    is ValueText.Theme -> mode.localizedDisplayName()
    is ValueText.Font -> font.localizedDisplayName()
}

/** The end of a row in the settings menu. [spoken] is for a [text] that is too short when only heard. */
internal data class HomeValue(val text: ValueText, val spoken: ValueText? = null, val isError: Boolean = false)

internal data class Schedule(val enabled: Boolean, val count: Int, val unit: ScheduleUnit)

/** What the settings menu shows of the pages behind it. */
internal data class SettingsHomeState(
    val theme: ThemeMode,
    val libraryLayout: LibraryDisplayMode,
    val libraryUpdates: Schedule,
    val font: ReaderFont,
    val fontSize: Int,
    val readAloud: Boolean,
    val backup: Schedule,
)

/**
 * Null while the saved sign-in is still being read. A row has room for a word or two, so what is
 * wrong in full is only spoken here and shown on the page.
 */
internal fun accountValue(state: AccountSyncState): HomeValue? = when (accountRowLine(state)) {
    AccountRowLine.LOADING -> null
    AccountRowLine.SIGNED_OUT -> HomeValue(text(R.string.settings_value_signed_out))
    AccountRowLine.SIGNED_IN -> HomeValue(text(R.string.account_signed_in))
    AccountRowLine.EXPIRED ->
        HomeValue(text(R.string.settings_value_signed_out), spoken = text(R.string.settings_account_expired), isError = true)
    AccountRowLine.RESTORE_FAILED -> needsAttention(text(R.string.account_restore_failed_title))
    AccountRowLine.LIBRARY_CHOICE -> needsAttention(text(R.string.account_library_choice_title))
    AccountRowLine.LIMIT -> (syncLineOf(state.sync) as SyncLine.Quota).let { line ->
        if (line.pause != null) HomeValue(text(line.headline), isError = true)
        else needsAttention(text(line.headline))
    }
    AccountRowLine.REJECTED ->
        needsAttention(text(R.string.sync_status_rejected, (syncLineOf(state.sync) as? SyncLine.Rejected)?.count ?: 0))
    AccountRowLine.SYNC_FAILED -> HomeValue(text(R.string.settings_value_sync_failed), isError = true)
}

private fun needsAttention(why: ValueText) =
    HomeValue(text(R.string.settings_value_needs_attention), spoken = why, isError = true)

internal fun themeValue(mode: ThemeMode) = named(R.string.appearance_theme, ValueText.Theme(mode))

/** [tag] is a stored language of [AppLocale]. */
internal fun appLanguageValue(tag: String) = named(R.string.languages_app_language_title, appLanguageName(tag))

internal fun appLanguageName(tag: String): ValueText =
    if (tag == AppLocale.SYSTEM) text(R.string.language_option_system) else ValueText.Literal(AppLocale.nativeName(tag) ?: tag)

internal fun libraryLayoutValue(mode: LibraryDisplayMode) = named(
    R.string.settings_display_mode,
    text(
        when (mode) {
            LibraryDisplayMode.GRID -> R.string.settings_display_grid
            LibraryDisplayMode.LIST -> R.string.settings_display_list
        },
    ),
)

/** How often it runs, or Off. */
internal fun scheduleValue(schedule: Schedule): HomeValue {
    if (!schedule.enabled) return onOffValue(false)
    val interval = ValueText.Count(schedule.unit.plural, schedule.count)
    return HomeValue(interval, spoken = text(R.string.schedule_runs_every, interval))
}

internal fun readerValue(font: ReaderFont, size: Int) =
    named(R.string.reader_font, text(R.string.settings_value_font, ValueText.Font(font), size))

internal fun onOffValue(on: Boolean) = HomeValue(text(if (on) R.string.settings_value_on else R.string.settings_value_off))

/** [size] is already written for people, such as "1.9 MB". */
internal fun storageValue(size: String) =
    HomeValue(ValueText.Literal(size), spoken = text(R.string.data_usage_description, size))

/** A value of the one setting [name] of its page, which a listener can't tell from the row's title. */
private fun named(@StringRes name: Int, value: ValueText) =
    HomeValue(value, spoken = text(R.string.settings_value_named, text(name), value))
