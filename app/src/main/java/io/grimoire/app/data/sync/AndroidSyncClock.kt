package io.grimoire.app.data.sync

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.SyncClock
import java.security.SecureRandom

/**
 * The device's two clocks. `elapsedRealtime` counts from the boot, through deep sleep,
 * and no one can set it. Its generation is the number of the boot, so an anchor outlives
 * the process and ends with a reboot.
 *
 * On a device that does not tell the number, the generation is one no other process
 * has: the anchor then ends with the process.
 */
class AndroidSyncClock internal constructor(
    private val wall: () -> Long,
    private val elapsed: () -> Long,
    bootCount: () -> Int?,
) : SyncClock {
    constructor(context: Context) : this(
        wall = System::currentTimeMillis,
        elapsed = SystemClock::elapsedRealtime,
        bootCount = { readBootCount(context.contentResolver) },
    )

    /** A process does not outlive a boot, so it is read once. A real one is above 0 and a stand-in below. */
    private val boot: Long by lazy {
        bootCount()?.takeIf { it > 0 }?.toLong() ?: (SecureRandom().nextLong() or Long.MIN_VALUE)
    }

    override fun wallMillis(): Long = wall()
    override fun monotonicMillis(): Long = elapsed()
    override fun generation(): Long = boot

    private companion object {
        fun readBootCount(resolver: ContentResolver): Int? = try {
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT)
        } catch (_: Settings.SettingNotFoundException) {
            null
        } catch (_: RuntimeException) {
            // Some vendors guard the setting, and the provider can be away.
            null
        }
    }
}

/** Keeps the engine's monotonic anchor between runs of the app. It does nothing once it is out of date. */
interface AnchorStore {
    fun load(): MonotonicAnchor?

    /** Null forgets it. */
    fun save(anchor: MonotonicAnchor?)

    object None : AnchorStore {
        override fun load(): MonotonicAnchor? = null
        override fun save(anchor: MonotonicAnchor?) = Unit
    }
}

/**
 * An [AnchorStore] in a preferences file. The file is in no backup, unlike the database:
 * another device's monotonic clock has nothing to do with this one's.
 */
class PreferencesAnchorStore(private val preferences: SharedPreferences) : AnchorStore {
    constructor(context: Context) : this(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    override fun load(): MonotonicAnchor? = preferences.getString(ANCHOR, null)?.let(::decodeAnchor)

    override fun save(anchor: MonotonicAnchor?) = preferences.edit {
        if (anchor == null) remove(ANCHOR) else putString(ANCHOR, encodeAnchor(anchor))
    }

    companion object {
        const val FILE = "sync_clock"
        private const val ANCHOR = "anchor"
    }
}

/** Null for an anchor with no generation: nothing would end it. */
internal fun encodeAnchor(anchor: MonotonicAnchor): String? = anchor.generation?.let {
    "${anchor.serverTime} ${anchor.wallAtServerTime} ${anchor.monotonicAtServerTime} $it"
}

internal fun decodeAnchor(text: String): MonotonicAnchor? {
    val parts = text.split(' ').map { it.toLongOrNull() ?: return null }
    if (parts.size != 4) return null
    return MonotonicAnchor(parts[0], parts[1], parts[2], parts[3])
}
