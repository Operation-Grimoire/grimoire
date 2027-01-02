package io.grimoire.app.ui.settings

import androidx.annotation.StringRes
import io.grimoire.app.R
import io.grimoire.app.ui.ROUTE_ABOUT
import io.grimoire.app.ui.ROUTE_DOWNLOADS
import io.grimoire.app.ui.ROUTE_HISTORY
import io.grimoire.app.ui.ROUTE_SETTINGS_ACCOUNT
import io.grimoire.app.ui.ROUTE_SETTINGS_APPEARANCE
import io.grimoire.app.ui.ROUTE_SETTINGS_BACKUP
import io.grimoire.app.ui.ROUTE_SETTINGS_BROWSE
import io.grimoire.app.ui.ROUTE_SETTINGS_CONNECTIONS
import io.grimoire.app.ui.ROUTE_SETTINGS_CONTENT_LANGUAGES
import io.grimoire.app.ui.ROUTE_SETTINGS_DATA
import io.grimoire.app.ui.ROUTE_SETTINGS_HIDDEN
import io.grimoire.app.ui.ROUTE_SETTINGS_LANGUAGES
import io.grimoire.app.ui.ROUTE_SETTINGS_LIBRARY
import io.grimoire.app.ui.ROUTE_SETTINGS_LIBRARY_UPDATE
import io.grimoire.app.ui.ROUTE_SETTINGS_PRIVACY
import io.grimoire.app.ui.ROUTE_SETTINGS_READER
import io.grimoire.app.ui.ROUTE_SETTINGS_ROOT
import io.grimoire.app.ui.ROUTE_SETTINGS_TTS
import io.grimoire.app.ui.ROUTE_STATISTICS
import io.grimoire.app.ui.ROUTE_TOURS
import io.grimoire.app.ui.ROUTE_UPDATES
import io.grimoire.app.ui.ROUTE_UPDATE_ISSUES
import io.grimoire.app.ui.TopLevelDestination

/** A page that shows [SettingEntry] rows. [title] is what search shows under a result. */
internal enum class SettingsPage(val route: String, @param:StringRes val title: Int) {
    More(TopLevelDestination.More.route, R.string.more_title),
    Updates(ROUTE_UPDATES, R.string.updates_title),
    Downloads(ROUTE_DOWNLOADS, R.string.more_downloads),
    About(ROUTE_ABOUT, R.string.about_title),
    Settings(ROUTE_SETTINGS_ROOT, R.string.settings_title),
    Account(ROUTE_SETTINGS_ACCOUNT, R.string.settings_account_title),
    Appearance(ROUTE_SETTINGS_APPEARANCE, R.string.settings_appearance_title),
    Languages(ROUTE_SETTINGS_LANGUAGES, R.string.settings_languages_title),
    Library(ROUTE_SETTINGS_LIBRARY, R.string.settings_library_title),
    HiddenCategories(ROUTE_SETTINGS_HIDDEN, R.string.hidden_title),
    LibraryUpdates(ROUTE_SETTINGS_LIBRARY_UPDATE, R.string.settings_library_updates_title),
    Browse(ROUTE_SETTINGS_BROWSE, R.string.settings_browse_title),
    Reader(ROUTE_SETTINGS_READER, R.string.settings_reader_title),
    ReadAloud(ROUTE_SETTINGS_TTS, R.string.settings_tts_title),
    Backup(ROUTE_SETTINGS_BACKUP, R.string.settings_backup_title),
    Storage(ROUTE_SETTINGS_DATA, R.string.settings_data_title),
    Privacy(ROUTE_SETTINGS_PRIVACY, R.string.settings_privacy_title),
}

/** What must be true for a [SettingEntry] to exist on this device now. */
internal enum class SettingNeed {
    /** Android 12 or later. */
    DynamicColor,

    /** This build can connect to GitHub. */
    GitHub,
    SignedIn,
    ExtensionSync,

    /** The service takes the files of source books, or the setting is on. */
    SourceBooks,

    /** The account has a Book Locker, as far as is known. */
    LockerBooks,

    /** No PIN for hidden categories yet. */
    NoPin,

    /** A PIN is set and hidden categories are unlocked. */
    HiddenUnlocked,
}

/**
 * Every page and setting of More and Settings, in the order the pages show them. The rows on
 * the pages and the search both read this list, so a row can't have a name search doesn't know.
 *
 * @property page where the row is
 * @property opens the route of the page the row opens; null for a setting, which opens [page]
 * @property section the heading above the row, for a title that says too little without it
 * @property words other words people may look for, separated by commas
 * @property shownUnder the row to point at while this one is hidden
 * @property needs left out of search unless this holds
 * @property inSearch false for a row that search already covers by its page
 * @property hasRow false for a page that no fixed row opens
 */
internal enum class SettingEntry(
    val page: SettingsPage,
    @param:StringRes val title: Int,
    val opens: String? = null,
    @param:StringRes val section: Int? = null,
    @param:StringRes val words: Int? = null,
    val shownUnder: SettingEntry? = null,
    val needs: SettingNeed? = null,
    val inSearch: Boolean = true,
    val hasRow: Boolean = true,
) {
    Updates(SettingsPage.More, R.string.more_updates, opens = ROUTE_UPDATES),
    History(SettingsPage.More, R.string.more_history, opens = ROUTE_HISTORY, words = R.string.search_words_history),
    Downloads(SettingsPage.More, R.string.more_downloads, opens = ROUTE_DOWNLOADS),
    Statistics(SettingsPage.More, R.string.more_statistics, opens = ROUTE_STATISTICS),
    Incognito(SettingsPage.More, R.string.more_incognito, words = R.string.search_words_incognito),
    Settings(SettingsPage.More, R.string.settings_title, opens = ROUTE_SETTINGS_ROOT),
    About(SettingsPage.More, R.string.more_about, opens = ROUTE_ABOUT),

    UpdateProblems(
        SettingsPage.Updates, R.string.update_issues_title, opens = ROUTE_UPDATE_ISSUES,
        words = R.string.search_words_update_problems, hasRow = false,
    ),

    ParallelDownloads(SettingsPage.Downloads, R.string.downloads_parallel, words = R.string.search_words_parallel_downloads),

    UpdateCheck(SettingsPage.About, R.string.about_check_updates, words = R.string.search_words_update_check),
    Changelog(SettingsPage.About, R.string.about_show_changelog, words = R.string.search_words_changelog),
    UpdateChannel(SettingsPage.About, R.string.about_update_channel, words = R.string.search_words_update_channel),
    UpdatePopups(SettingsPage.About, R.string.about_update_popups),
    BuildDetails(SettingsPage.About, R.string.about_build_details),
    Tours(SettingsPage.About, R.string.more_tours, opens = ROUTE_TOURS, words = R.string.search_words_tours),

    Account(
        SettingsPage.Settings, R.string.settings_account_title, opens = ROUTE_SETTINGS_ACCOUNT,
        words = R.string.search_words_account,
    ),
    Appearance(SettingsPage.Settings, R.string.settings_appearance_title, opens = ROUTE_SETTINGS_APPEARANCE),
    Languages(SettingsPage.Settings, R.string.settings_languages_title, opens = ROUTE_SETTINGS_LANGUAGES),
    Library(SettingsPage.Settings, R.string.settings_library_title, opens = ROUTE_SETTINGS_LIBRARY),
    LibraryUpdates(
        SettingsPage.Settings, R.string.settings_library_updates_title, opens = ROUTE_SETTINGS_LIBRARY_UPDATE,
        words = R.string.search_words_library_updates,
    ),
    Browse(SettingsPage.Settings, R.string.settings_browse_title, opens = ROUTE_SETTINGS_BROWSE),
    Reader(SettingsPage.Settings, R.string.settings_reader_title, opens = ROUTE_SETTINGS_READER),
    ReadAloud(
        SettingsPage.Settings, R.string.settings_tts_title, opens = ROUTE_SETTINGS_TTS,
        words = R.string.search_words_read_aloud,
    ),
    Backup(
        SettingsPage.Settings, R.string.settings_backup_title, opens = ROUTE_SETTINGS_BACKUP,
        words = R.string.search_words_backup,
    ),
    Storage(
        SettingsPage.Settings, R.string.settings_data_title, opens = ROUTE_SETTINGS_DATA,
        words = R.string.search_words_storage,
    ),
    Privacy(
        SettingsPage.Settings, R.string.settings_privacy_title, opens = ROUTE_SETTINGS_PRIVACY,
        words = R.string.search_words_privacy,
    ),
    GitHub(
        SettingsPage.Settings, R.string.connections_github, opens = ROUTE_SETTINGS_CONNECTIONS,
        words = R.string.search_words_github, needs = SettingNeed.GitHub,
    ),

    SaveSourceBooks(SettingsPage.Account, R.string.source_book_auto, needs = SettingNeed.SourceBooks),
    DownloadLockerBooks(SettingsPage.Account, R.string.book_locker_auto_download, needs = SettingNeed.LockerBooks),
    SyncExtensions(SettingsPage.Account, R.string.extsync_title, needs = SettingNeed.ExtensionSync),
    SyncNow(SettingsPage.Account, R.string.account_sync_now, needs = SettingNeed.SignedIn),
    SignOut(
        SettingsPage.Account, R.string.account_sign_out,
        words = R.string.search_words_sign_out, needs = SettingNeed.SignedIn,
    ),

    Theme(SettingsPage.Appearance, R.string.appearance_theme, words = R.string.search_words_theme),
    DynamicColor(
        SettingsPage.Appearance, R.string.appearance_dynamic_color,
        words = R.string.search_words_dynamic_color, needs = SettingNeed.DynamicColor,
    ),
    AppColorTheme(SettingsPage.Appearance, R.string.reader_settings_color_theme),
    SynopsisLinks(SettingsPage.Appearance, R.string.appearance_synopsis_links),
    Haptics(SettingsPage.Appearance, R.string.behavior_haptics, words = R.string.search_words_haptics),

    AppLanguage(SettingsPage.Languages, R.string.languages_app_language_title),
    ContentLanguages(
        SettingsPage.Languages, R.string.content_languages_title, opens = ROUTE_SETTINGS_CONTENT_LANGUAGES,
        words = R.string.search_words_content_languages,
    ),

    LibraryLayout(SettingsPage.Library, R.string.settings_display_mode, words = R.string.search_words_layout),
    LibraryColumns(
        SettingsPage.Library, R.string.settings_columns, words = R.string.search_words_columns,
        shownUnder = LibraryLayout,
    ),
    AllTab(SettingsPage.Library, R.string.library_settings_show_all),
    HiddenCategories(
        SettingsPage.Library, R.string.library_settings_hidden, opens = ROUTE_SETTINGS_HIDDEN,
        words = R.string.search_words_hidden_categories,
    ),
    LockedTotals(SettingsPage.Library, R.string.library_settings_locked_totals),
    UnreadBadge(SettingsPage.Library, R.string.library_settings_unread_badge),
    ReadBadge(SettingsPage.Library, R.string.library_settings_read_badge),
    DownloadedBadge(SettingsPage.Library, R.string.library_settings_downloaded_badge),
    LockedBadge(SettingsPage.Library, R.string.library_settings_locked_badge),
    RatingBadge(SettingsPage.Library, R.string.library_settings_rating_badge),
    EpubBadge(SettingsPage.Library, R.string.library_settings_epub_badge),

    SetUpPin(SettingsPage.HiddenCategories, R.string.hidden_setup_pin_action, needs = SettingNeed.NoPin),
    ChangePin(SettingsPage.HiddenCategories, R.string.hidden_change_pin, needs = SettingNeed.HiddenUnlocked),
    BiometricUnlock(
        SettingsPage.HiddenCategories, R.string.hidden_biometric,
        words = R.string.search_words_biometric, needs = SettingNeed.HiddenUnlocked,
    ),
    HiddenInAllTab(SettingsPage.HiddenCategories, R.string.hidden_show_in_all, needs = SettingNeed.HiddenUnlocked),
    RemovePin(SettingsPage.HiddenCategories, R.string.hidden_remove_pin_action, needs = SettingNeed.HiddenUnlocked),

    AutomaticUpdates(
        SettingsPage.LibraryUpdates, R.string.library_update_automatic, words = R.string.search_words_schedule,
    ),
    UpdateOnWifi(SettingsPage.LibraryUpdates, R.string.library_update_wifi_only, shownUnder = AutomaticUpdates),
    UpdateWhileCharging(SettingsPage.LibraryUpdates, R.string.library_update_charging_only, shownUnder = AutomaticUpdates),
    UpdateEpubs(SettingsPage.LibraryUpdates, R.string.library_update_include_epubs),
    UpdateConcurrency(
        SettingsPage.LibraryUpdates, R.string.library_update_concurrency, words = R.string.search_words_update_concurrency,
    ),
    UpdateNow(SettingsPage.LibraryUpdates, R.string.library_update_now, words = R.string.search_words_update_now),

    BrowseLayout(SettingsPage.Browse, R.string.settings_display_mode, words = R.string.search_words_layout),
    BrowseColumns(
        SettingsPage.Browse, R.string.settings_columns, words = R.string.search_words_columns,
        shownUnder = BrowseLayout,
    ),
    PinnedInGroups(SettingsPage.Browse, R.string.browse_settings_pinned_groups),
    PrivateExtensions(
        SettingsPage.Browse, R.string.browse_settings_private_extensions, words = R.string.search_words_private_extensions,
    ),
    NovelUpdatesOnBrowse(
        SettingsPage.Browse, R.string.browse_settings_nu_shortcuts, section = R.string.settings_novelupdates_title,
    ),
    NovelUpdatesOnNovels(
        SettingsPage.Browse, R.string.nu_settings_show_section, section = R.string.settings_novelupdates_title,
    ),

    ReaderColorTheme(
        SettingsPage.Reader, R.string.reader_settings_color_theme, words = R.string.search_words_reader_theme,
    ),
    ReaderFont(SettingsPage.Reader, R.string.reader_font, words = R.string.search_words_font),
    FontSize(SettingsPage.Reader, R.string.reader_font_size, words = R.string.search_words_font_size),
    LineHeight(SettingsPage.Reader, R.string.reader_line_height, words = R.string.search_words_line_height),
    ParagraphSpacing(SettingsPage.Reader, R.string.reader_paragraph_spacing),
    AutoMarkRead(SettingsPage.Reader, R.string.reader_settings_auto_mark, words = R.string.search_words_auto_mark),
    ScreenRotation(SettingsPage.Reader, R.string.reader_settings_rotation, words = R.string.search_words_rotation),
    HideStatusBar(SettingsPage.Reader, R.string.reader_settings_hide_status_bar, words = R.string.search_words_status_bar),
    ChapterProgress(SettingsPage.Reader, R.string.reader_settings_chapter_progress),
    NovelProgress(SettingsPage.Reader, R.string.reader_settings_novel_progress),
    AnimateGrimoire(SettingsPage.Reader, R.string.reader_settings_animate_grimoire),
    HideImages(SettingsPage.Reader, R.string.reader_settings_hide_images, words = R.string.search_words_hide_images),

    /** Has the name of its page, so search lists the page alone. */
    ReadAloudSwitch(SettingsPage.ReadAloud, R.string.tts_enable, inSearch = false),
    SpeechEngine(SettingsPage.ReadAloud, R.string.tts_speech_engine, shownUnder = ReadAloudSwitch),
    SpeechApiKey(
        SettingsPage.ReadAloud, R.string.tts_api_key, section = R.string.tts_elevenlabs, shownUnder = SpeechEngine,
    ),
    SpeechSpeed(
        SettingsPage.ReadAloud, R.string.tts_speech_rate, words = R.string.search_words_speech_speed,
        shownUnder = ReadAloudSwitch,
    ),
    SpeechPitch(SettingsPage.ReadAloud, R.string.tts_pitch, shownUnder = SpeechEngine),
    AutoAdvance(SettingsPage.ReadAloud, R.string.tts_auto_advance, shownUnder = ReadAloudSwitch),
    Voices(SettingsPage.ReadAloud, R.string.tts_voices, shownUnder = ReadAloudSwitch),

    BackupFolder(SettingsPage.Backup, R.string.backup_folder),
    BackUpNow(SettingsPage.Backup, R.string.backup_now),
    RestoreBackup(SettingsPage.Backup, R.string.onboarding_restore_action, words = R.string.search_words_restore),
    AutomaticBackup(SettingsPage.Backup, R.string.backup_automatic, words = R.string.search_words_schedule),
    BackupOnWifi(SettingsPage.Backup, R.string.backup_wifi_only, shownUnder = AutomaticBackup),
    BackupWhileCharging(SettingsPage.Backup, R.string.backup_charging_only, shownUnder = AutomaticBackup),

    CoverCache(SettingsPage.Storage, R.string.data_cover_cache),
    BrowseData(SettingsPage.Storage, R.string.data_browse),
    RemovedBooks(SettingsPage.Storage, R.string.data_removed_books),
    InstallerFiles(SettingsPage.Storage, R.string.data_installer_files),

    CrashReports(SettingsPage.Privacy, R.string.privacy_crash_reports),
    UsageAnalytics(SettingsPage.Privacy, R.string.privacy_usage_analytics),
    ;

    companion object {
        fun named(name: String): SettingEntry? = entries.firstOrNull { it.name == name }
    }
}
