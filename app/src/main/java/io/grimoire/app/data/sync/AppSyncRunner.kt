package io.grimoire.app.data.sync

import android.content.Context
import android.os.Build
import android.util.Log
import io.grimoire.app.BuildConfig
import io.grimoire.app.R
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.reading.DeferredChapterRelease
import io.grimoire.reading.sync.HttpAccountRemote
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SyncDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID

/**
 * The [SyncRunner] of the app's own database. It reaches the service with [client]
 * and hears of the library's changes from Room. Making one starts nothing.
 */
fun appSyncRunner(
    context: Context,
    database: AppDatabase,
    client: OkHttpClient,
    scope: CoroutineScope,
    books: SyncedBookFiles? = null,
    extensionLane: AndroidExtensionLane? = null,
    sourcePackageFor: (Long) -> String? = LibraryMirror::defaultSourcePackageFor,
    sourceNameFor: (Long) -> String? = { null },
    deferIfChapterActive: (Long, Boolean) -> Boolean = { _, _ -> false },
    isChapterOpen: (Long) -> Boolean = { false },
    deferredReleases: Flow<DeferredChapterRelease> = emptyFlow(),
    onDeferredReconcileFailure: (Exception) -> Unit = { Log.w("GrimoireSync", "Failed to reconcile deferred chapter progress", it) },
    network: SyncNetwork = SyncNetwork.AlwaysUsable,
    onOfflineWait: () -> Unit = {},
    awaitSourceNames: suspend () -> Unit = {},
): SyncRunner {
    val transport = OkHttpSyncTransport(client)
    return SyncRunner(
        database = RoomSyncDatabase(database),
        scope = scope,
        device = SyncDevice(SyncDevice.Platform.ANDROID, BuildConfig.VERSION_NAME, "${Build.MANUFACTURER} ${Build.MODEL}"),
        remoteFor = { session -> HttpSyncRemote.withRefresh(session.endpoint, session::idToken, transport) },
        changes = database.invalidationTracker.createFlow(*SYNCED_TABLES, emitInitialState = false),
        clock = AndroidSyncClock(context),
        anchors = PreferencesAnchorStore(context),
        installation = installationId(context.noBackupFilesDir.resolve("sync-installation")),
        books = books,
        extensionLane = extensionLane,
        extensionsEnabled = { extensionLane?.enabled == true },
        sourcePackageFor = sourcePackageFor,
        sourceNameFor = sourceNameFor,
        deferIfChapterActive = deferIfChapterActive,
        isChapterOpen = isChapterOpen,
        deferredReleases = deferredReleases,
        fallbackChapterName = { number ->
            if (number != null && number >= 0.0 && number.isFinite()) {
                context.getString(R.string.novel_chapter_number, LibraryMirror.formatChapterNumber(number))
            } else {
                context.getString(R.string.novel_untitled_chapter)
            }
        },
        onDeferredReconcileFailure = onDeferredReconcileFailure,
        network = network,
        onOfflineWait = onOfflineWait,
        awaitSourceNames = awaitSourceNames,
        accountFor = { session -> HttpAccountRemote(session, transport) },
    )
}

/** A random id of this install, made on first use, in a file backups leave out. */
internal fun installationId(file: File): () -> String {
    val id = lazy {
        file.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().also { file.writeText(it) }
    }
    return { id.value }
}

/** The app's tables whose changes the mirror notes. */
private val SYNCED_TABLES = arrayOf("novels", "categories", "chapters", "reading_history")
