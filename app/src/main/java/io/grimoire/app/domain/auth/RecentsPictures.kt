package io.grimoire.app.domain.auth

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * A frame belongs to one specific public view of the shelves. A late query, a
 * rotated window or a frame submitted before another unlock cannot clear the guard.
 * Unlock can race a frame callback on the UI thread or a PIN change from sync.
 */
internal class RecentsPictures<W>(private val enable: (W, Boolean) -> Unit) {
    class Session(val unlocked: Boolean)
    class PublicFrame
    val session = MutableStateFlow(Session(false))
    val frame = MutableStateFlow<PublicFrame?>(null)

    private val books = mutableSetOf<W>()
    private val overlays = mutableSetOf<W>()
    private val drawn = mutableSetOf<W>()

    @Synchronized fun created(window: W, showsBooks: Boolean) {
        if (showsBooks) books.add(window) else overlays.add(window)
        enable(window, enabled(window))
    }

    @Synchronized fun destroyed(window: W) {
        books.remove(window)
        overlays.remove(window)
        drawn.remove(window)
    }

    @Synchronized fun enabled(window: W): Boolean =
        if (window in books) window in drawn else books.isNotEmpty() && drawn.containsAll(books)

    @Synchronized fun sessionChanged(unlocked: Boolean) {
        hide()
        session.value = Session(unlocked)
        if (!unlocked) frame.value = PublicFrame()
    }

    @Synchronized fun categoriesChanged(source: Session, hidden: Boolean) {
        if (session.value !== source) return
        if (hidden) hide() else frame.value = PublicFrame()
    }

    private fun hide() {
        frame.value = null
        drawn.clear()
        books.forEach { enable(it, false) }
        overlays.forEach { enable(it, false) }
    }

    // A commit can arrive without focus and focus can return before Compose sees
    // the loss. A static page then has no reason to restart the effect or redraw.
    suspend fun restore(window: W, request: PublicFrame, requestFrame: (() -> Unit) -> () -> Unit) {
        while (frame.value === request && !enabled(window)) {
            val unregister = requestFrame { drawn(window, request) }
            try {
                delay(250) // Retry the draw only. Time alone never enables a picture.
            } finally {
                unregister()
            }
        }
    }

    @Synchronized fun drawn(window: W, request: PublicFrame) {
        if (frame.value !== request || window !in books || !drawn.add(window)) return
        enable(window, true)
        // A translucent sign-in activity can show the window underneath.
        if (drawn.containsAll(books)) overlays.forEach { enable(it, true) }
    }
}
