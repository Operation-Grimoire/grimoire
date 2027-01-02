package io.grimoire.app.di

import android.content.Context
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import io.grimoire.app.auth.account.PortalApi
import java.time.Clock
import com.operationleyline.cardea.android.KeystoreAttemptStore
import com.operationleyline.cardea.android.KeystoreSessionStore
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.auth.account.AccountCells
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.FileCellStore
import io.grimoire.app.auth.account.AccountIdentity
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.CardeaAccountIdentity
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.preferences.IncognitoManager
import io.grimoire.app.data.book.BookFileStore
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.reading.ActiveReaderTracker
import io.grimoire.app.data.tts.TtsPlaybackManager
import io.grimoire.app.data.tts.TtsPlaybackState
import io.grimoire.app.extension.ExtensionManager
import io.grimoire.app.extension.syncedSourceNameFor
import io.grimoire.app.data.sync.AndroidSyncNetwork
import io.grimoire.app.data.sync.BookLockerSync
import io.grimoire.app.data.sync.LockerDownloads
import io.grimoire.app.data.sync.OkHttpBookFileTransport
import io.grimoire.app.data.sync.OkHttpNudgeConnector
import io.grimoire.app.data.sync.OkHttpSyncTransport
import io.grimoire.app.data.sync.RoomSyncDatabase
import io.grimoire.app.data.sync.SendOnLeave
import io.grimoire.app.data.sync.SendOnLeaveWorker
import io.grimoire.app.data.sync.askForWork
import io.grimoire.app.data.sync.SyncNetwork
import io.grimoire.app.data.sync.SyncNudges
import io.grimoire.app.data.sync.SyncIncognito
import io.grimoire.app.data.sync.SyncOnForeground
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.appSyncRunner
import io.grimoire.app.domain.auth.HiddenCategoriesAuthManager
import io.grimoire.app.domain.auth.HiddenLockSync
import io.grimoire.app.domain.auth.RunnerHiddenLockSync
import io.grimoire.app.util.isMainProcess
import io.grimoire.reading.sync.HttpBookLocker
import io.grimoire.reading.sync.HttpCellRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.Optional
import javax.inject.Provider
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Something other than sign-in steering the app's sync runner: a debug build's `adb`
 * connection (see `DebugSync`). While [held], sign-in leaves the runner alone. A release
 * build binds none.
 */
fun interface SyncHold {
    fun held(): Boolean
}

@Module
@InstallIn(SingletonComponent::class)
abstract class SyncHoldModule {
    @BindsOptionalOf
    abstract fun syncHold(): SyncHold
}

/** The scope account sign-in and sync run in, for as long as the app does. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class SyncScope

/**
 * The Grimoire account (Cardea sign-in, sessions in the Keystore) and the one
 * [SyncRunner] of the app's database. Debug builds steer the same runner over `adb`.
 */
@Module
@InstallIn(SingletonComponent::class)
object AccountModule {
    @Provides
    @Singleton
    @SyncScope
    fun provideSyncScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Provides
    @Singleton
    fun provideAccountConfig(): AccountConfig = AccountConfig.fromBuildConfig()

    @Provides
    @Singleton
    fun provideSyncNetwork(@ApplicationContext context: Context): SyncNetwork = AndroidSyncNetwork(context)

    @Provides
    @Singleton
    fun provideSyncRunner(
        @ApplicationContext context: Context,
        database: AppDatabase,
        client: OkHttpClient,
        @SyncScope scope: CoroutineScope,
        books: BookLockerSync,
        extensionManager: dagger.Lazy<ExtensionManager>,
        extensions: io.grimoire.app.data.sync.AndroidExtensionLane,
        activeReader: ActiveReaderTracker,
        network: SyncNetwork,
        incognito: IncognitoManager,
    ): SyncRunner = appSyncRunner(
        context = context,
        database = database,
        client = client,
        scope = scope,
        books = books,
        extensionLane = extensions,
        sourcePackageFor = { sourceId ->
            if (sourceId == LOCAL_SOURCE_ID) LOCAL_PKG
            else extensionManager.get().installedExtensions.value.firstOrNull { it.id == sourceId }?.info?.packageName
        },
        sourceNameFor = { sourceId ->
            extensionManager.get().extensions.value.syncedSourceNameFor(sourceId)
        },
        deferIfChapterActive = activeReader::deferIfActive,
        isChapterOpen = activeReader::isActive,
        deferredReleases = activeReader.releasedDeferred,
        network = network,
        onOfflineWait = { askForWork({ incognito.enabled.value }) { SendOnLeaveWorker.enqueueIfNeeded(context) } },
        awaitSourceNames = { withTimeoutOrNull(1_500L) { extensionManager.get().awaitReady() } },
    )

    /** Imported books' files in the Book Locker, moved by the [SyncRunner] after each sync. */
    @Provides
    @Singleton
    fun provideBookLockerSync(
        database: AppDatabase,
        client: OkHttpClient,
        files: BookFileStore,
        importer: BookImporter,
        hidden: Provider<HiddenCategoriesAuthManager>,
        runner: Provider<SyncRunner>,
        account: Provider<AccountSync>,
    ): BookLockerSync {
        val transport = OkHttpSyncTransport(client)
        val fileTransport = OkHttpBookFileTransport(client)
        return BookLockerSync(
            database = RoomSyncDatabase(database),
            lockerFor = { session -> HttpBookLocker(session, transport, fileTransport) },
            original = files::original,
            place = files::place,
            fileChanges = files.changes,
            imported = { url, name -> importer.importOriginal(url, name) },
            sourceImported = { sourceId, url, file, sha ->
                importer.importSourceFile(sourceId, url, file, sha)
            },
            importedByItself = { sourceId, url, file, info, wanted ->
                importer.importByItself(sourceId, url, file, info, wanted)
            },
            unlocked = { hidden.get().isUnlocked.value },
            session = { runner.get().connection?.session },
            signedInAccount = { account.get().downloadAccount() },
            changed = { runner.get().changed() },
        )
    }

    @Provides
    @Singleton
    fun provideAccountIdentity(
        @ApplicationContext context: Context,
        config: AccountConfig,
        @SyncScope scope: CoroutineScope,
    ): AccountIdentity {
        val clock = Clock.systemUTC()
        val prefix = "portal-${config.userPoolId}-${config.clientId}"
        return CardeaAccountIdentity(
            KeystoreSessionStore(context, "$prefix-session"),
            KeystoreAttemptStore(context, "$prefix-attempt"),
            scope, clock, PortalApi(config, clock),
        )
    }

    /** The account's home-region cell, asked at the default API and kept out of backups. */
    @Provides
    @Singleton
    fun provideAccountCells(
        @ApplicationContext context: Context,
        config: AccountConfig,
        client: OkHttpClient,
    ): AccountCells {
        val transport = OkHttpSyncTransport(client)
        return AccountCells(FileCellStore(context.noBackupFilesDir.resolve("account-cell.json")), config.apiUrl) { session ->
            HttpCellRemote(session, transport).bootstrap()
        }
    }

    @Provides
    @Singleton
    fun provideAccountSync(
        identity: AccountIdentity,
        runner: SyncRunner,
        config: AccountConfig,
        cells: AccountCells,
        @SyncScope scope: CoroutineScope,
        hold: Optional<SyncHold>,
        @ApplicationContext context: Context,
    ): AccountSync = AccountSync(
        identity, runner, config.apiUrl, scope, context.noBackupFilesDir.resolve("account-sign-out"),
        heldElsewhere = { hold.map { it.held() }.orElse(false) },
        cells = cells,
    )

    /** The Sync Nudge WebSocket, held while the app is in the foreground. */
    @Provides
    @Singleton
    fun provideSyncNudges(
        runner: SyncRunner,
        client: OkHttpClient,
        @SyncScope scope: CoroutineScope,
    ): SyncNudges = SyncNudges(
        runner, scope, SyncNudges.client(runner, OkHttpSyncTransport(client), OkHttpNudgeConnector(client)),
    )

    /** Syncs for the saved account when the app starts, in the main process only. */
    @Provides
    @IntoSet
    fun startAccountSync(@ApplicationContext context: Context, sync: dagger.Lazy<AccountSync>): AppStartHook =
        AppStartHook { if (isMainProcess(context)) sync.get().start() }

    /**
     * Whoever comes back to the app sees what they read elsewhere, and while it is in the
     * foreground, changes from other devices arrive over the nudge socket. Leaving the app
     * closes the socket and sends the reading place.
     */
    @Provides
    @IntoSet
    fun syncOnForeground(
        @ApplicationContext context: Context,
        runner: dagger.Lazy<SyncRunner>,
        nudges: dagger.Lazy<SyncNudges>,
        account: dagger.Lazy<AccountSync>,
        leaving: dagger.Lazy<SendOnLeave>,
    ): AppStartHook = AppStartHook {
        if (isMainProcess(context)) {
            nudges.get().start()
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                SyncOnForeground(
                    background = {
                        nudges.get().background()
                        leaving.get().left()
                    },
                ) {
                    runner.get().returned()
                    nudges.get().foreground()
                    account.get().onForeground()
                },
            )
        }
    }

    @Provides
    @Singleton
    fun provideSendOnLeave(
        @ApplicationContext context: Context,
        runner: SyncRunner,
        incognito: IncognitoManager,
        @SyncScope scope: CoroutineScope,
    ): SendOnLeave = SendOnLeave(runner, scope, { incognito.enabled.value }) { SendOnLeaveWorker.enqueue(context) }

    /** Read-aloud that ends with nobody looking at the app is the last thing that kept it running. */
    @Provides
    @IntoSet
    fun sendWhenReadAloudEnds(
        @ApplicationContext context: Context,
        playback: dagger.Lazy<TtsPlaybackManager>,
        nudges: dagger.Lazy<SyncNudges>,
        leaving: dagger.Lazy<SendOnLeave>,
        @SyncScope scope: CoroutineScope,
    ): AppStartHook = AppStartHook {
        if (isMainProcess(context)) {
            scope.launch {
                playback.get().state
                    .map { it == TtsPlaybackState.IDLE || it == TtsPlaybackState.ERROR }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { ended -> if (ended && !nudges.get().inForeground.value) leaving.get().left() }
            }
        }
    }

    /** Books of the Book Locker that are missing here come by themselves. */
    @Provides
    @IntoSet
    fun startLockerDownloads(
        @ApplicationContext context: Context, downloads: dagger.Lazy<LockerDownloads>, @SyncScope scope: CoroutineScope,
    ): AppStartHook = AppStartHook { if (isMainProcess(context)) downloads.get().start(scope) }

    /** The hidden-categories PIN goes through the app's one runner. */
    @Provides
    @Singleton
    fun provideHiddenLockSync(runner: SyncRunner): HiddenLockSync = RunnerHiddenLockSync(runner)

    /** After each sync, the PIN on this device and the account's lock are brought in line. */
    @Provides
    @IntoSet
    fun followHiddenLock(
        @ApplicationContext context: Context,
        auth: dagger.Lazy<HiddenCategoriesAuthManager>,
        @SyncScope scope: CoroutineScope,
    ): AppStartHook = AppStartHook {
        if (isMainProcess(context)) scope.launch { auth.get().followSync() }
    }

    /** What is read in incognito stays on the device: the mirror's triggers hear of the switch, also when nothing is written. */
    @Provides
    @IntoSet
    fun syncIncognito(
        @ApplicationContext context: Context,
        database: dagger.Lazy<AppDatabase>,
        incognito: IncognitoManager,
        @SyncScope scope: CoroutineScope,
    ): AppStartHook = AppStartHook {
        if (isMainProcess(context)) {
            scope.launch {
                val quiet = SyncIncognito(RoomSyncDatabase(database.get()))
                quiet.follow(incognito.enabled) { Log.w("GrimoireSync", "Could not pass the incognito switch to sync", it) }
            }
        }
    }
}
