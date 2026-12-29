package io.grimoire.app.ui.screen.extensions

import io.grimoire.app.auth.github.GitHubAccount
import io.grimoire.app.auth.github.GitHubAuthStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch

class ExtensionsAccountTest {
    @Test fun thePageWaitsForTheStoredAccountOffTheCallingThreadThenFollowsSignOut() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val opened = CompletableDeferred<Thread>()
        val release = CountDownLatch(1)
        val store = GitHubAuthStore { error("Memory only") }
        store.save(GitHubAccount("token", "reader", 1))
        try {
            val connected = scope.githubConnection {
                opened.complete(Thread.currentThread())
                release.await()
                store
            }
            withTimeout(10_000) {
                assertNotSame(Thread.currentThread(), opened.await())
                assertNull(connected.value)
                release.countDown()
                assertEquals(true, connected.first { it != null })
                store.clear()
                assertEquals(false, connected.first { it != true })
            }
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun aBrokenStoreResolvesAndASignInDuringInitializationIsObserved() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            withTimeout(10_000) {
                val store = GitHubAuthStore { throw java.io.IOException("unavailable") }
                val connected = scope.githubConnection { store }
                assertEquals(false, connected.first { it != null })
                val opening = scope.githubConnection {
                    store.save(GitHubAccount("token", "reader", 1))
                    store
                }
                assertEquals(true, opening.first { it != null })
                assertEquals(true, connected.first { it == true })
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun leavingWhileTheStoreIsOpeningCancelsTheWaitingRefresh() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val opened = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val finished = CompletableDeferred<Unit>()
        val store = GitHubAuthStore { error("Memory only") }
        val connected = scope.githubConnection {
            opened.complete(Unit)
            release.await()
            finished.complete(Unit)
            store
        }
        var requested = false
        val refresh = scope.launch {
            connected.first { it != null }
            requested = true
        }
        try {
            withTimeout(10_000) {
                opened.await()
                scope.cancel()
                release.countDown()
                finished.await()
                refresh.join()
                assertFalse(requested)
                assertNull(connected.value)
            }
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

}
