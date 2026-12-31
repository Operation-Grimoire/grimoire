package io.grimoire.reading.epub

/**
 * The pages that count as read when a source EPUB moves to the shared list, so that a finished book stays finished
 * and a book read up to a chapter has no unread pages before it. This is the whole new list in its order. [wasRead]
 * is whether a chapter the app had before is read, or null for a page that is new in the list.
 *
 * A new page is read when the next chapter after it that is not new is read, or the last one before it when none
 * follows. An app keeps this on the device: it is no mark of the reader, so it is never sent and in no backup.
 */
fun <T> List<T>.newPagesRead(wasRead: (T) -> Boolean?): List<T> {
    val read = map(wasRead)
    val last = read.lastOrNull { it != null }
    return filterIndexed { at, _ -> read[at] == null && (read.drop(at).firstOrNull { it != null } ?: last) == true }
}
