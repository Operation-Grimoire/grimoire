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
        if (counter < MAX_COUNTER) Hlc(wallMillis, counter + 1, device) else Hlc(wallMillis + 1, 0, device)

    companion object {
        const val MAX_COUNTER = 65_535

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
