package io.grimoire.app.data.sync

import android.os.Build
import io.grimoire.app.BuildConfig
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SyncDevice
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * The [SyncRunner] of the app's own database. It reaches the service with [client]
 * and hears of the library's changes from Room. Making one starts nothing.
 */
fun appSyncRunner(database: AppDatabase, client: OkHttpClient, scope: CoroutineScope): SyncRunner {
    val transport = OkHttpSyncTransport(client)
    return SyncRunner(
        database = RoomSyncDatabase(database),
        scope = scope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, BuildConfig.VERSION_NAME, "${Build.MANUFACTURER} ${Build.MODEL}"),
        remoteFor = { connection -> HttpSyncRemote(connection.endpoint, { connection.token }, transport) },
        changes = database.invalidationTracker.createFlow(*SYNCED_TABLES, emitInitialState = false),
    )
}

/** The app's tables whose changes the mirror notes. */
private val SYNCED_TABLES = arrayOf("novels", "categories", "chapters")
