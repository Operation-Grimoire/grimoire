package io.grimoire.app.auth.github

import android.content.SharedPreferences
import dagger.internal.DoubleCheck
import dagger.internal.Provider
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class GitHubFirstRequestTest {
    private val opened = AtomicInteger()
    private val stored = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
    ) { _, method, _ -> if (method.name == "getLong") 1L else if (method.name == "getString") "secret" else error(method.name) } as SharedPreferences

    // What Hilt makes of a singleton asked for as Lazy.
    private val store: dagger.Lazy<GitHubAuthStore> = DoubleCheck.lazy<Provider<GitHubAuthStore>, GitHubAuthStore>(Provider {
        GitHubAuthStore { opened.incrementAndGet(); stored }
    })
    private val interceptor = GitHubAuthInterceptor(store)

    private fun send(url: String): Request {
        var sent: Request? = null
        val request = Request.Builder().url(url).build()
        val chain = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Interceptor.Chain::class.java)) { _, method, args ->
            when (method.name) {
                "request" -> request
                "proceed" -> (args[0] as Request).let {
                    sent = it
                    Response.Builder().request(it).protocol(Protocol.HTTP_1_1).code(200).message("").body("".toResponseBody()).build()
                }
                else -> error(method.name)
            }
        } as Interceptor.Chain
        interceptor.intercept(chain).close()
        return sent!!
    }

    @Test fun firstRequestsFromSeveralThreadsOpenTheStoreOnceAndAllCarryTheAccount() {
        val go = CountDownLatch(1)
        val answers = Collections.synchronizedList(mutableListOf<String?>())
        val threads = List(16) { thread { go.await(); answers += send("https://api.github.com/x").header("Authorization") } }
        go.countDown()
        threads.forEach { it.join(20_000) }
        assertEquals(16, answers.size)
        assertTrue("$answers", answers.all { it != null && "secret" in it })
        assertEquals(1, opened.get())
    }

    @Test fun aRequestToAnotherHostNeverOpensTheStore() {
        send("https://books.example.org/a")
        assertEquals(0, opened.get())
    }
}
