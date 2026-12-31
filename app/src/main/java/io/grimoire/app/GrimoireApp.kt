package io.grimoire.app

import androidx.core.content.ContextCompat
import android.content.IntentFilter
import android.content.Intent
import android.content.BroadcastReceiver
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp
import dagger.Lazy
import io.grimoire.app.data.backup.BackupScheduler
import io.grimoire.app.data.cache.CoverPreloader
import io.grimoire.app.data.crash.CrashLogStore
import io.grimoire.app.data.crash.AptabaseCrashReporter
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.libraryupdate.ChapterListRefresher
import io.grimoire.app.data.libraryupdate.LibraryUpdateScheduler
import io.grimoire.app.data.local.SourceIdMigrator
import io.grimoire.app.data.local.TransientNovelPruner
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.schedule.ScheduleMigrator
import io.grimoire.app.domain.auth.HiddenRelock
import io.grimoire.app.di.AppStartHook
import io.grimoire.app.di.GitHubAuthorized
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.repo.ExtensionRepository
import io.grimoire.app.ui.component.ExtensionIconFetcher
import io.grimoire.app.ui.component.ExtensionIconKeyer
import io.grimoire.api.network.NetworkContext
import io.grimoire.app.util.AppLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import io.grimoire.app.data.libraryupdate.LibraryUpdateWorker
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltAndroidApp
class GrimoireApp : Application(), ImageLoaderFactory, Configuration.Provider {

    @Inject lateinit var novels: Lazy<io.grimoire.app.data.local.dao.NovelDao>
    @Inject internal lateinit var recents: Lazy<Recents>
    @Inject lateinit var hiddenRelock: HiddenRelock
    @Inject lateinit var incognito: IncognitoManager
    @Inject lateinit var removedBooks: Lazy<io.grimoire.app.data.storage.RemovedBookObserver>
    @Inject lateinit var coverPreloader: Lazy<CoverPreloader>
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var backupScheduler: BackupScheduler
    @Inject lateinit var libraryUpdateScheduler: LibraryUpdateScheduler
    @Inject internal lateinit var firstChapterLists: Lazy<io.grimoire.app.data.libraryupdate.FirstChapterLists>
    @Inject lateinit var scheduleMigrator: ScheduleMigrator
    @Inject lateinit var sourceIdMigrator: SourceIdMigrator
    @Inject lateinit var extensionManager: Lazy<ExtensionManager>
    @Inject lateinit var extensionRepository: Lazy<ExtensionRepository>
    @Inject lateinit var webImages: Lazy<io.grimoire.app.data.download.WebChapterImages>
    @Inject lateinit var chapterImageStore: ChapterImageStore
    @Inject lateinit var chapterListRefresher: Lazy<ChapterListRefresher>
    @Inject lateinit var transientNovelPruner: TransientNovelPruner
    @Inject lateinit var crashLogStore: CrashLogStore
    @Inject lateinit var crashReporter: AptabaseCrashReporter
    @Inject lateinit var analytics: io.grimoire.app.data.analytics.Analytics
    @Inject lateinit var analyticsPreferences: io.grimoire.app.data.preferences.AnalyticsPreferences
    /** Lazy: the start does not need it. The GitHub account's store, which is slow to open, waits for a request to GitHub. */
    @Inject @GitHubAuthorized lateinit var imageHttpClient: Lazy<OkHttpClient>
    @Inject lateinit var startHooks: Set<@JvmSuppressWildcards AppStartHook>

    private var launchWorkStarted = false

    override fun attachBaseContext(base: Context) {
        // Wrap the application context too so strings resolved off the app context
        // (notifications, foreground services) follow the chosen UI language.
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components {
            add(ExtensionIconKeyer())
            add(ExtensionIconFetcher.Factory(this@GrimoireApp, extensionManager))
        }
        // Reuse the @GitHubAuthorized extension network stack so:
        //  - covers carry the WebView cf_clearance cookie + matching
        //    User-Agent (default stack), so Cloudflare-protected sites
        //    (e.g. Foxaholic) serve images rather than a challenge page;
        //  - extension icons hosted in private GitHub repos receive the
        //    Bearer token and the Accept: application/octet-stream the
        //    api.github.com asset endpoint requires.
        // Lambda form keeps client init off the main thread.
        .okHttpClient {
            // Some cover hosts (e.g. LibGen) hotlink-protect images and answer
            // 200 with an empty body unless the request carries a same-site
            // Referer. Add the image's own origin as Referer when none is set —
            // harmless for hosts that ignore it, and it makes protected covers
            // load without coupling the loader to any one source.
            imageHttpClient.get().newBuilder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    if (request.header("Referer") != null) {
                        chain.proceed(request)
                    } else {
                        chain.proceed(
                            request.newBuilder()
                                .header("Referer", "${request.url.scheme}://${request.url.host}/")
                                .build(),
                        )
                    }
                }
                .build()
        }
        .memoryCache {
            MemoryCache.Builder(this)
                .maxSizePercent(0.15)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(filesDir.resolve("image_cache"))
                .maxSizeBytes(256L * 1024 * 1024) // 256 MB
                .build()
        }
        .respectCacheHeaders(false)
        .crossfade(true)
        .build()

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
        if (Build.VERSION.SDK_INT >= 33) registerActivityLifecycleCallbacks(recents.get())
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            analyticsPreferences.crashReportsEnabled.changes().collect {
                // Diagnostics must not crash the app if its journal/work storage fails.
                runCatching { crashReporter.applyPreference(it) }
            }
        }
        AppLocale.migrateToSystem(this)
        // Keep analytics enabled state in sync with the usage preference (default on).
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            analyticsPreferences.usageAnalyticsEnabled.changes().collect {
                analytics.setEnabled(this@GrimoireApp, it)
            }
        }
        NetworkContext.init(this)
        val channel = NotificationChannel(
            DOWNLOAD_CHANNEL_ID,
            getString(R.string.notification_channel_downloads),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.notification_channel_downloads_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        // A notification sent before a book moved to a hidden shelf can still be in the shade.
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            val manager = getSystemService(NotificationManager::class.java)
            novels.get().hiddenBookIds().distinctUntilChanged().collect { ids ->
                if (ids.isNotEmpty()) {
                    val hidden = ids.mapTo(hashSetOf()) { LibraryUpdateWorker.NOVEL_NOTIF_ID_BASE + it.toInt() }
                    runCatching {
                        // Tagged alerts contain counts only, including on the next app launch.
                        manager.activeNotifications.filter { it.tag == null && it.id in hidden }.forEach { manager.cancel(it.id) }
                    }
                }
            }
        }
        // Also while the app is in the background, when no screen of it pauses.
        ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = hiddenRelock.screenOff()
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!launchWorkStarted) {
                    launchWorkStarted = true
                    ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) { removedBooks.get().observe() }
                    coverPreloader.get().start()
                    ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
                        extensionRepository.get().checkForUpdatesOnLaunch()
                    }
                }
                hiddenRelock.returned()
                // Await the usage preference (and lazily init the SDK) before tracking, so the
                // first cold-start open isn't dropped by the enable-collect racing onStart.
                ProcessLifecycleOwner.get().lifecycleScope.launch {
                    val on = analyticsPreferences.usageAnalyticsEnabled.changes().first()
                    analytics.setEnabled(this@GrimoireApp, on)
                    analytics.track(io.grimoire.app.data.analytics.AnalyticsEvent.APP_OPENED)
                }
            }

            override fun onResume(owner: LifecycleOwner) = hiddenRelock.resumed()

            override fun onStop(owner: LifecycleOwner) {
                hiddenRelock.left()
                incognito.saveAgain()
                // Fires for real backgrounding *and* app-driven excursions (SAF picker,
                // share sheet, in-app browser) — as for the relock. Dropped unless
                // usage analytics is enabled; onStart already initialised the SDK.
                analytics.track(io.grimoire.app.data.analytics.AnalyticsEvent.APP_BACKGROUNDED)
                // Drop stale browse rows that aged past the grace window this session.
                ProcessLifecycleOwner.get().lifecycleScope.launch {
                    runCatching { transientNovelPruner.prune() }
                }
            }
        })

        val backupChannel = NotificationChannel(
            BACKUP_CHANNEL_ID,
            getString(R.string.notification_channel_backups),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.notification_channel_backups_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(backupChannel)

        val appUpdateChannel = NotificationChannel(
            APP_UPDATE_CHANNEL_ID,
            getString(R.string.notification_channel_app_updates),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply { description = getString(R.string.notification_channel_app_updates_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(appUpdateChannel)

        val libraryUpdateChannel = NotificationChannel(
            LIBRARY_UPDATE_CHANNEL_ID,
            getString(R.string.notification_channel_library_updates),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.notification_channel_library_updates_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(libraryUpdateChannel)

        val ttsChannel = NotificationChannel(
            TTS_CHANNEL_ID,
            getString(R.string.notification_channel_tts),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.notification_channel_tts_desc) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ttsChannel)

        // Carry old fixed-frequency prefs into the new count + unit model before
        // the schedulers read them, so an upgraded install keeps its schedule.
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            scheduleMigrator.migrateIfNeeded()
            // Re-key pre-existing libraries onto the package-derived source ids.
            runCatching { sourceIdMigrator.migrateIfNeeded() }
            backupScheduler.applyPreferredSchedule()
            libraryUpdateScheduler.applyPreferredSchedule()
            firstChapterLists.get().start(this)
            // Clear browse rows left stale by previous sessions on cold start.
            runCatching { transientNovelPruner.prune() }
        }
        // A refresh that was saved right before the app was closed: its illustrations follow now.
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            runCatching { if (chapterImageStore.novelsWithMoves().isNotEmpty()) chapterListRefresher.get().finishInterrupted() }
            runCatching { webImages.get().cleanPreviousVersions() }
        }
        // Runs app-wide startup hooks (account sync, foreground refresh/nudges, hidden-lock sync, incognito sync, and debug hooks).
        startHooks.forEach { it.onAppStart() }
    }

    /**
     * Records uncaught exceptions to disk before the process dies, then hands
     * off to whatever handler was installed before us (the system handler that
     * shows the "app stopped" dialog and kills the process). The saved report is
     * surfaced on the next launch via [CrashLogStore.hasPendingCrash].
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { crashReporter.captureCrash(throwable) }
            runCatching { crashLogStore.save(throwable, thread) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "downloads"
        const val BACKUP_CHANNEL_ID = "backups"
        const val APP_UPDATE_CHANNEL_ID = "app_updates"
        const val TTS_CHANNEL_ID = "tts"
        const val LIBRARY_UPDATE_CHANNEL_ID = "library_updates"
    }
}
