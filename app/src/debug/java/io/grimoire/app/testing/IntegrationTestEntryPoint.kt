package io.grimoire.app.testing

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.grimoire.app.data.libraryupdate.LibraryUpdater
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.preferences.AnalyticsPreferences
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.preferences.OnboardingPreferences
import io.grimoire.app.data.preferences.ReaderPreferences
import io.grimoire.app.data.preferences.TourPreferences
import io.grimoire.app.data.reading.AndroidOpenedHistory
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager

/** Debug-host access to real bindings. No replacement providers; absent from the release source set. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface IntegrationTestEntryPoint {
    fun extensionLane(): io.grimoire.app.data.sync.AndroidExtensionLane
    fun appPreferences(): io.grimoire.app.data.preferences.AppPreferences
    fun uiPreferences(): io.grimoire.app.data.preferences.UiPreferences
    fun appLanguages(): io.grimoire.app.data.preferences.AppLanguagePreferences
    fun githubAuth(): io.grimoire.app.auth.github.GitHubAuthStore
    fun extensionTrust(): io.grimoire.app.extension.ExtensionTrust
    fun repositoryAccess(): io.grimoire.app.extension.repo.RepositoryAccess
    fun accountSync(): io.grimoire.app.auth.account.AccountSync
    fun database(): AppDatabase
    fun bookImporter(): io.grimoire.app.data.book.BookImporter
    fun bookLocker(): io.grimoire.app.data.sync.BookLockerSync
    fun syncRunner(): io.grimoire.app.data.sync.SyncRunner
    fun libraryPreferences(): io.grimoire.app.data.preferences.LibraryPreferences
    fun libraryRemoval(): io.grimoire.app.data.library.LibraryRemoval
    fun removedBookFiles(): io.grimoire.app.data.storage.RemovedBookFiles
    fun onboarding(): OnboardingPreferences
    fun reader(): ReaderPreferences
    fun tours(): TourPreferences
    fun analytics(): AnalyticsPreferences
    fun incognito(): IncognitoManager
    fun openedHistory(): AndroidOpenedHistory
    fun hiddenCategories(): HiddenCategoriesAuthManager
    fun downloadManager(): io.grimoire.app.data.download.DownloadManager
    fun downloadQueue(): io.grimoire.app.data.download.AndroidDownloadQueue
    fun downloadRepository(): io.grimoire.reading.storage.DownloadRepository
    fun chapterLists(): io.grimoire.app.data.libraryupdate.ChapterListRefresher
    fun libraryUpdater(): LibraryUpdater
    fun playback(): io.grimoire.app.data.tts.TtsPlaybackManager
    fun extensionManager(): io.grimoire.app.extension.ExtensionManager
    fun privateExtensionInstaller(): io.grimoire.app.extension.privateext.PrivateExtensionInstaller
    fun privateExtensionStore(): io.grimoire.app.extension.privateext.PrivateExtensionStore
    fun extensionPackageParser(): io.grimoire.app.extension.ExtensionPackageParser
    fun extensionLoader(): io.grimoire.app.extension.ExtensionLoader
}
