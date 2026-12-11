package com.surfwhack.tv.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Redgifs: rate-limit replies are waited out and retried, identical requests shared, answers reused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RedgifsRateLimitTest {
    private val server = MockWebServer()
    private val trending = AtomicInteger(0)
    private val niche = AtomicInteger(0)
    private var limitTrending = 1

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v2/auth/temporary" -> MockResponse().setBody("""{"token": "T"}""")
                request.path == "/v2/feeds/trending/popular" ->
                    if (trending.incrementAndGet() <= limitTrending) MockResponse().setResponseCode(429).setHeader("Retry-After", "1")
                    else MockResponse().setBody("""{"gifs": [], "pages": 1}""")
                request.path!!.startsWith("/v2/niches/cats") -> { niche.incrementAndGet(); Thread.sleep(300); MockResponse().setBody("""{"niche": {"id": "cats", "name": "Cats"}}""") }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun api() = RedgifsApi(OkHttpClient(), server.url("/").toString().removeSuffix("/"), minGapMs = 0)

    @Test
    fun waitsOutA429AndRetries() = runBlocking {
        val started = System.currentTimeMillis()
        val page = api().trending()
        assertTrue(page.items.isEmpty())
        assertEquals(2, trending.get())
        assertTrue("didn't wait for Retry-After", System.currentTimeMillis() - started >= 900)
    }

    @Test
    fun givesUpWithAClearMessage() = runBlocking {
        limitTrending = 100
        val api = RedgifsApi(OkHttpClient(), server.url("/").toString().removeSuffix("/"), minGapMs = 0)
        try {
            api.trending()
            org.junit.Assert.fail("no error")
        } catch (e: ApiException) {
            assertEquals(429, e.status)
            assertTrue(e.message!!.contains("Wait a minute"))
        }
        assertEquals(4, trending.get())
    }

    @Test
    fun sharesAndReusesAnswers() = runBlocking {
        val api = api()
        // three at once: one request
        (1..3).map { async { runCatching { api.nicheInfo("cats") } } }.awaitAll()
        assertEquals(1, niche.get())
        // again soon after: from the cache
        runCatching { api.nicheInfo("cats") }
        assertEquals(1, niche.get())
    }
}
