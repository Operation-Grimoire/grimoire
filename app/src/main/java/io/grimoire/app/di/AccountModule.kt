package io.grimoire.app.di

import android.content.Context
import com.operationleyline.cardea.CardeaClient
import com.operationleyline.cardea.android.KeystoreAttemptStore
import com.operationleyline.cardea.android.KeystoreSessionStore
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.auth.account.AccountConfig
import io.grimoire.app.auth.account.AccountIdentity
import io.grimoire.app.auth.account.AccountSync
import io.grimoire.app.auth.account.CardeaAccountIdentity
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.sync.SyncRunner
import io.grimoire.app.data.sync.appSyncRunner
import io.grimoire.app.util.isMainProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.Optional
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
    fun provideSyncRunner(
        @ApplicationContext context: Context,
        database: AppDatabase,
        client: OkHttpClient,
        @SyncScope scope: CoroutineScope,
    ): SyncRunner = appSyncRunner(context, database, client, scope)

    /** One client for the life of the app, as Cardea asks: it shares refreshes between callers. */
    @Provides
    @Singleton
    fun provideCardeaClient(@ApplicationContext context: Context, config: AccountConfig): CardeaClient =
        CardeaClient(
            config.cardea(),
            sessions = KeystoreSessionStore(context, "grimoire-account-session"),
            // Survives Android ending the app while the person is in the browser.
            attempts = KeystoreAttemptStore(context, "grimoire-account-attempt"),
        )

    @Provides
    @Singleton
    fun provideAccountIdentity(client: CardeaClient, @SyncScope scope: CoroutineScope): AccountIdentity =
        CardeaAccountIdentity(client, scope)

    @Provides
    @Singleton
    fun provideAccountSync(
        identity: AccountIdentity,
        runner: SyncRunner,
        config: AccountConfig,
        @SyncScope scope: CoroutineScope,
        hold: Optional<SyncHold>,
        @ApplicationContext context: Context,
    ): AccountSync = AccountSync(
        identity, runner, config.apiUrl, scope, context.noBackupFilesDir.resolve("account-sign-out"),
        heldElsewhere = { hold.map { it.held() }.orElse(false) },
    )

    /** Syncs for the saved account when the app starts, in the main process only. */
    @Provides
    @IntoSet
    fun startAccountSync(@ApplicationContext context: Context, sync: dagger.Lazy<AccountSync>): AppStartHook =
        AppStartHook { if (isMainProcess(context)) sync.get().start() }
}
