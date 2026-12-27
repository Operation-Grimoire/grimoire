package io.grimoire.reading.storage

/**
 * Capture this object when reading starts producing input, and replace it on each privacy
 * switch. A delayed scroll or speech callback may start a write only in its original public
 * period. Already accepted public writes can finish. Explicit edits never use this gate.
 */
class ReadingPeriod(val incognito: Boolean) {
    fun canRecordIn(current: ReadingPeriod): Boolean = !incognito && this === current
}
