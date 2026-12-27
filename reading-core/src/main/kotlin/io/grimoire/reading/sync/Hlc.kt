package io.grimoire.reading.sync

/**
 * A hybrid logical clock stamp. Edits that resolve by recency carry one, and the
 * newest wins: by time, then counter, then device id.
 */
data class Hlc(val wallMillis: Long, val counter: Int, val deviceId: String) : Comparable<Hlc> {
    init {
        require(wallMillis >= 0 && counter in 0..MAX_COUNTER) { "Invalid stamp" }
    }

    override fun compareTo(other: Hlc): Int =
        compareValuesBy(this, other, Hlc::wallMillis, Hlc::counter, Hlc::deviceId)

    /** A stamp of [device] that is newer than this one. */
    fun after(device: String): Hlc =
        if (counter + 1 < CORRECTION_START) Hlc(wallMillis, counter + 1, device) else Hlc(wallMillis + 1, 0, device)

    internal val isCorrection get() = counter >= CORRECTION_START

    companion object {
        const val MAX_COUNTER = 65_535

        // A corrected extension time can precede the latest accepted library stamp. Reserve
        // the top 1,024 ticks so even a long-since superseded local edit cannot share its HLC.
        private const val CORRECTION_START = MAX_COUNTER - 1_023

        internal fun corrected(wall: Long, device: String, previous: Hlc?): Hlc {
            if (previous == null || previous.wallMillis < wall) return Hlc(wall, CORRECTION_START, device)
            if (previous.counter == MAX_COUNTER) return Hlc(previous.wallMillis + 1, CORRECTION_START, device)
            return Hlc(previous.wallMillis, maxOf(CORRECTION_START, previous.counter + 1), device)
        }

        /** The service refuses a stamp further ahead of its own time than this. */
        const val MAX_AHEAD_MILLIS = 2 * 60 * 1000L

        /**
         * The stamp for a new edit made at [wallMillis]: never at or below a stamp in
         * [above], so the edit beats every change the device has seen or queued.
         */
        fun stamp(wallMillis: Long, device: String, vararg above: Hlc?): Hlc {
            val clock = Hlc(wallMillis.coerceAtLeast(0), 0, device)
            val newest = above.filterNotNull().maxOrNull()
            return if (newest != null && newest >= clock) newest.after(device) else clock
        }

        fun newest(a: Hlc?, b: Hlc?): Hlc? = if (a == null || (b != null && b > a)) b else a
    }
}

/**
 * Wall and monotonic time for stamping sync edits.
 *
 * The wall clock can jump when NTP or the user changes device time. The monotonic
 * clock advances steadily while the device stays booted (Android:
 * `SystemClock.elapsedRealtime()`, Desktop: `System.nanoTime()`), and resets across
 * reboots or process restarts.
 *
 * [generation] identifies the monotonic epoch (for example Android's
 * `Settings.Global.BOOT_COUNT`). Whenever [generation] changes or [monotonicMillis]
 * returns null, any [MonotonicAnchor] is invalidated so a stale monotonic reading is
 * never reused.
 */
interface SyncClock {
    /** Current wall-clock time in epoch milliseconds. */
    fun wallMillis(): Long

    /** Monotonic time in milliseconds, or null when unavailable. */
    fun monotonicMillis(): Long? = null

    /**
     * Identifies the monotonic clock epoch. A change invalidates any in-memory
     * [MonotonicAnchor]. Defaults to null (constant epoch within one process).
     */
    fun generation(): Long? = null

    companion object {
        /** Default JVM clock backed by [System.currentTimeMillis] and [System.nanoTime]. */
        val SYSTEM: SyncClock = object : SyncClock {
            override fun wallMillis(): Long = System.currentTimeMillis()
            override fun monotonicMillis(): Long = Math.floorDiv(System.nanoTime(), 1_000_000L)
        }

        /** Adapts a wall-clock-only lambda (no monotonic anchor). */
        fun wallOnly(wallClock: () -> Long): SyncClock = object : SyncClock {
            override fun wallMillis(): Long = wallClock()
        }
    }
}

/**
 * Monotonic anchor `M` paired with the persisted `(S, W)` anchor (`serverTime`,
 * `wallAtServerTime`) from the same server response.
 *
 * [SyncStore] does not hold it. A platform whose monotonic clock outlives the process
 * (Android's counts from the boot) may keep it and give it to the next [SyncEngine];
 * one whose clock does not (`System.nanoTime`) must not. It is ignored when it belongs
 * to another `(S, W)`, when [generation] changed, or when the monotonic clock moved
 * backwards, until the next server response establishes a fresh anchor.
 */
data class MonotonicAnchor(
    val serverTime: Long,
    val wallAtServerTime: Long,
    val monotonicAtServerTime: Long,
    val generation: Long? = null,
)
