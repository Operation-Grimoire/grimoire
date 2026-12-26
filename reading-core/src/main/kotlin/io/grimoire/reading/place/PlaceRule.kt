package io.grimoire.reading.place

import io.grimoire.reading.sync.Hlc

/** A place in a chapter that an edit set: how far in, and the edit's stamp. */
data class StampedPlace(
    /** From 0, the top, to 1, the end. */
    val fraction: Double,
    val stamp: Hlc,
)

/**
 * Something on another device that the reader of a chapter is told of, once and quietly.
 * It is kept on this device only, until the reader answers it, and is never synced.
 */
sealed interface PlaceOffer {
    /** When this device kept it, in milliseconds. */
    val keptAt: Long

    /** "You were further on another device." Going there is an ordinary move to [fraction]. */
    data class Further(val fraction: Double, override val keptAt: Long) : PlaceOffer

    /** "You finished this chapter on another device." Going on is an ordinary move to the next chapter. */
    data class Finished(override val keptAt: Long) : PlaceOffer
}

/** What a device knows of a chapter when a record of it arrives, before it writes any of it. */
data class PlaceArrival(
    /** The place in this device's own table. */
    val local: Double?,

    /** A place set on this device still waits to be sent, so the arriving one is not taken. */
    val localWaits: Boolean,

    /** The chapter is marked read here. */
    val readBefore: Boolean,

    /** It is once the record is taken. A mark that waits to be sent keeps its value. */
    val readAfter: Boolean,

    /** The place in the record this device had stored, or null when it had none. */
    val known: StampedPlace?,

    /** The place in the arriving record, with the record's stamp. */
    val arriving: StampedPlace?,

    /** This device's id, as in its own stamps. */
    val device: String,

    /** The chapter is open in this device's reader, which never moves the page: the arriving place is not taken yet. */
    val open: Boolean = false,

    /** The place in this device's table was made in Incognito. */
    val incognito: Boolean = false,
)

/**
 * The rule for reading places that every app follows: **the newest place wins, and a
 * clearly further one is never dropped silently.**
 *
 * The service keeps the newest place, so going back to re-read works. This is the other
 * half: which place a device keeps for an offer ([arrived]), when it forgets it ([moved]),
 * and what a chapter that is being opened does with a place that arrives ([opensAt]).
 * Nothing here waits, stores or sends. In particular a place set on this device is sent as
 * always, whether an offer is open or not.
 */
object PlaceRule {
    /** How much further a place has to be to count as clearly further: five percentage points. */
    const val FURTHER = 0.05

    /** The longest a chapter that opens waits for the latest place. */
    const val OPEN_WAIT_MILLIS = 1_500L

    /** A fetch that ended this recently is not repeated for a chapter that opens. */
    const val RECENT_FETCH_MILLIS = 5_000L

    /** How long an offer is kept without an answer: 30 days. */
    const val KEEP_MILLIS = 30L * 24 * 60 * 60 * 1000

    /** [place] is clearly further in the chapter than [than]. Where nothing was read, any place from [FURTHER] on is. */
    fun isFurther(place: Double?, than: Double?): Boolean =
        place != null && place.isFinite() && place - (than ?: 0.0) >= FURTHER - ROUNDING

    /**
     * What to keep for the reader once [arrival] is taken, given what was kept before.
     * Call it for every arriving record of a chapter, before any of it is written, and
     * store the result in the same transaction. Null: keep nothing, and forget [kept].
     *
     * A further place is kept when a newer, lower one from another device replaces it, and
     * when it arrives and is not taken, because this device's own later place waits to be sent
     * or the chapter is open. It is not when the device that had set the further place is the
     * one that went back. Call it once more when an open chapter closes and the place it put
     * off is taken, with the [known][PlaceArrival.known] place of when it was put off.
     */
    fun arrived(kept: PlaceOffer?, arrival: PlaceArrival, now: Long): PlaceOffer? = with(arrival) {
        val held = kept?.takeIf { it.isFresh(now) }
        if (incognito) return held
        if (readAfter) {
            // Finished elsewhere while it is open and unfinished here. Otherwise a finished chapter offers nothing.
            return when {
                !open -> null
                !readBefore -> PlaceOffer.Finished(now)
                else -> held as? PlaceOffer.Finished
            }
        }
        val before = (held as? PlaceOffer.Further)?.takeIf { it.fraction < 1.0 }
        val stays = localWaits || open
        val localPlace = local?.let { effectivePlace(read = false, it) }
        val arrivingPlace = arriving?.fraction?.let { effectivePlace(read = false, it) }
        val knownPlace = known?.fraction?.let { effectivePlace(read = false, it) }
        val place = if (stays || arrivingPlace == null) localPlace else arrivingPlace
        val lost = when {
            arriving == null || arrivingPlace == null -> null
            stays -> arrivingPlace.takeIf {
                arriving.stamp.deviceId != device && it != knownPlace && isFurther(it, localPlace)
            }
            known != null && knownPlace == localPlace && known.stamp.deviceId == arriving.stamp.deviceId -> null
            else -> localPlace?.takeIf { isFurther(it, arrivingPlace) }
        }
        val furthest = if (lost == null || (before != null && before.fraction >= lost)) before else PlaceOffer.Further(lost, now)
        furthest?.takeIf { isFurther(it.fraction, place) }
    }

    /**
     * What is left of [kept] while the chapter stands at [place] on this device and is marked
     * read here or not ([read]). Reading up to the kept place, or to the end, answers the offer.
     */
    fun moved(kept: PlaceOffer?, place: Double?, read: Boolean, now: Long): PlaceOffer? {
        val current = place?.let { effectivePlace(read, it) }
        return when (kept) {
            is PlaceOffer.Further -> kept.takeIf { !read && it.fraction < 1.0 && it.isFresh(now) && isFurther(it.fraction, current) }
            is PlaceOffer.Finished -> kept.takeIf { read && it.isFresh(now) && (current ?: 0.0) < 1.0 }
            null -> null
        }
    }

    /**
     * Where a chapter that is being opened goes when the fetch it asked for has brought
     * [latest], or null to stay. [opened] is the place it opened at. Once the reader
     * [hasMoved] the app never moves the page by itself. A chapter that another device
     * [finished][finishedMeanwhile] does not jump to its end: it gets an offer.
     */
    fun opensAt(opened: Double?, latest: Double?, hasMoved: Boolean, finishedMeanwhile: Boolean): Double? =
        latest?.takeIf { !hasMoved && !finishedMeanwhile && it.isFinite() && it != opened }

    /**
     * How long a chapter that opens waits for the latest place. Not at all when no answer can
     * come ([canFetch] is false: offline, signed out, in Incognito, or asked by the service to
     * hold off), or when a fetch ended [sinceLastFetch] milliseconds ago and that is recent.
     */
    fun openWait(canFetch: Boolean, sinceLastFetch: Long?): Long =
        if (!canFetch || (sinceLastFetch != null && sinceLastFetch in 0 until RECENT_FETCH_MILLIS)) 0 else OPEN_WAIT_MILLIS

    private fun PlaceOffer.isFresh(now: Long) = now - keptAt < KEEP_MILLIS

    /** Places go through floats and text on the way; 0.85 - 0.80 has to count as [FURTHER]. */
    const val ROUNDING = 1e-6
}
