package io.grimoire.app.data.sync

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncOnForegroundTest {
    @Test fun eachReturnToTheAppAsksOnce() {
        val process = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        var asked = 0
        process.lifecycle.addObserver(SyncOnForeground { asked++ })
        assertEquals(0, asked)
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(1, asked)
        // A dialog over the app pauses it. It did not leave.
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(1, asked)
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        process.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertEquals(2, asked)
    }
}
