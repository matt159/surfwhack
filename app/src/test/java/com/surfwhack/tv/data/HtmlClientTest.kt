package com.surfwhack.tv.data

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.surfwhack.tv.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/** HtmlClient against a local web server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HtmlClientTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var robots: MockResponse = MockResponse().setBody("User-agent: *\nDisallow: /secret\n")

    private fun html(body: String) = MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html><body>$body</body></html>")

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                requested += path
                return when (path) {
                    "/robots.txt" -> robots
                    "/list?page=1" -> html("""
                        <a class="item" href="/item/1">One</a>
                        <a class="item" href="item/2">Two</a>
                        <a class="item" href="/item/1#top">One again</a>
                        <a class="item" href="mailto:x@example.invalid">mail</a>
                        <a class="item" href="https://elsewhere.invalid/x">off-site</a>
                        <a rel="next" href="/list?page=2">Next</a>""")
                    "/list?page=2" -> html("""<a class="item" href="/item/3">Three</a><a href="/list?page=3">›</a>""")
                    "/list?page=3" -> html("""<a class="item" href="/item/4">Four</a><span>The end</span>""")
                    "/old" -> MockResponse().setResponseCode(301).setHeader("Location", "/list?page=3")
                    "/away" -> MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.invalid/")
                    "/sneaky" -> MockResponse().setResponseCode(302).setHeader("Location", "/secret/page")
                    "/data.json" -> MockResponse().setHeader("Content-Type", "application/json").setBody("{}")
                    "/big" -> MockResponse().setHeader("Content-Type", "text/html").setBody("x".repeat(3000))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun client(minIntervalMs: Long = 0, maxBytes: Int = 1 shl 20) =
        HtmlClient(http, server.url("/").toString(), "Test site", minIntervalMs, maxPageBytes = maxBytes)

    private fun error(block: suspend () -> Unit): String =
        runCatching { runBlocking { block() } }.exceptionOrNull().let { it as? ApiException ?: throw AssertionError("expected ApiException, got $it") }.message!!

    @Test
    fun parsesPagesAndLinks() = runBlocking {
        val c = client()
        val doc = c.document("/list", mapOf("page" to "1"))
        val links = c.links(doc, "a.item")
        val base = server.url("/").toString().trimEnd('/')
        assertEquals(listOf("$base/item/1", "$base/item/2", "https://elsewhere.invalid/x"), links.map { it.url })
        assertEquals("One", links.first().text)
        assertEquals(listOf("$base/item/1", "$base/item/2"), c.links(doc, "a.item", sameSiteOnly = true).map { it.url })
    }

    @Test
    fun followsNextPageLinksToTheEnd() = runBlocking {
        val c = client()
        val texts = ArrayList<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val p = c.page(cursor, "/list?page=1") { d -> c.links(d, "a.item", sameSiteOnly = true).map { it.text } }
            texts += p.items
            cursor = p.next
            pages++
        } while (cursor != null && pages < 10)
        assertEquals(3, pages) // rel="next", then the "›" link, then nothing
        assertEquals(listOf("One", "Two", "Three", "Four"), texts)
    }

    @Test
    fun robotsTxtIsObeyed() {
        val c = client()
        assertTrue(error { c.document("/secret/page") }.contains("robots.txt"))
        assertTrue("/secret/page" !in requested)
        // A redirect into a disallowed area is stopped too.
        assertTrue(error { c.document("/sneaky") }.contains("robots.txt"))
        assertTrue("/secret/page" !in requested)
        // robots.txt is read once and cached.
        runBlocking { c.document("/list?page=3"); c.document("/list?page=3") }
        assertEquals(1, requested.count { it == "/robots.txt" })
    }

    @Test
    fun missingRobotsTxtAllowsEverything() = runBlocking {
        robots = MockResponse().setResponseCode(404)
        client().document("/list?page=3")
        assertTrue("/list?page=3" in requested)
    }

    @Test
    fun unreadableRobotsTxtBlocksEverything() {
        robots = MockResponse().setResponseCode(503)
        assertTrue(error { client().document("/list?page=3") }.contains("robots.txt"))
        assertTrue("/list?page=3" !in requested)
    }

    @Test
    fun pacesRequestsAndHonoursCrawlDelay() {
        val start = System.currentTimeMillis()
        runBlocking { client(minIntervalMs = 300).let { c -> c.document("/list?page=3"); c.document("/list?page=3") } }
        // robots.txt, page, page: two gaps of at least 300 ms.
        assertTrue(System.currentTimeMillis() - start >= 600)

        robots = MockResponse().setBody("User-agent: *\nCrawl-delay: 1\n")
        val start2 = System.currentTimeMillis()
        runBlocking { client(minIntervalMs = 0).let { c -> c.document("/list?page=3"); c.document("/list?page=3") } }
        assertTrue(System.currentTimeMillis() - start2 >= 1000)
    }

    @Test
    fun redirectsAndErrors() = runBlocking {
        val c = client()
        assertEquals("The end", c.document("/old").select("span").text()) // on-site redirect followed
        assertTrue(error { c.document("/away") }.contains("another website"))
        assertTrue(error { c.document("https://elsewhere.invalid/page") }.contains("isn't part of this site"))
        assertTrue(error { c.document("/missing") }.contains("isn't on Test site"))
        assertTrue(error { c.document("/data.json") }.contains("not a web page"))
        assertTrue(error { client(maxBytes = 1000).document("/big") }.contains("too large"))
        assertNull(c.nextPageUrl(c.document("/list?page=3")))
    }
}

/** A site built on HtmlClient, through the app's real feed pipeline. */
object HtmlSite {
    val ID: ProviderId = ProviderId.find("HTMLSITE") ?: ProviderId.register("HTMLSITE", "HTML site", "t8:")
}

class HtmlSiteProvider(private val web: HtmlClient) : ExternalProvider(HtmlSite.ID) {
    override suspend fun explore(sort: SortMode, cursor: String?) = web.page(cursor, "/gallery") { doc ->
        doc.select("figure").map { f ->
            val src = f.selectFirst("video")!!.absUrl("src")
            MediaItem(
                id = mediaId(f.attr("data-id")), creator = "site", title = f.selectFirst("figcaption")!!.text(), niches = emptyList(),
                kind = MediaKind.VIDEO, hdUrl = src, sdUrl = src, thumb = "", poster = "", width = 1, height = 1,
                hasAudio = true, durationSec = 0f, provider = HtmlSite.ID,
            )
        }
    }

    override suspend fun group(groupId: String, sort: SortMode, cursor: String?) = CursorPage<MediaItem>(emptyList(), null)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HtmlProviderPipelineTest {
    private val server = MockWebServer()

    @Before
    fun start() {
        fun fig(n: Int) = """<figure data-id="$n"><video src="/v/$n.mp4"></video><figcaption>Clip $n</figcaption></figure>"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/robots.txt" -> MockResponse().setBody("User-agent: *\nAllow: /\n")
                "/gallery" -> MockResponse().setHeader("Content-Type", "text/html").setBody("${fig(1)}${fig(2)}<a rel=\"next\" href=\"/gallery?p=2\">Next</a>")
                "/gallery?p=2" -> MockResponse().setHeader("Content-Type", "text/html").setBody("${fig(2)}${fig(3)}")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    @Test
    fun exploreFeedFromWebPages() {
        val app: App = ApplicationProvider.getApplicationContext()
        val provider = HtmlSiteProvider(HtmlClient(OkHttpClient(), server.url("/").toString(), "HTML site", minIntervalMs = 0))
        val feeds = FeedStore(Providers(listOf(RedgifsProvider(app.redgifs), provider)), ProviderLock(app.prefs), app.prefs, app.history,
            CoroutineScope(SupervisorJob() + Dispatchers.Main))
        app.prefs.provider = HtmlSite.ID
        val feed = feeds.get(FeedSource.Explore)
        val deadline = System.currentTimeMillis() + 10_000
        while ((feed.isLoading || feed.items.size < 3) && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(listOf("t8:1", "t8:2", "t8:3"), feed.items.map { it.id }) // clip 2 appears on both pages: shown once
        assertTrue(feed.items.first().hdUrl.endsWith("/v/1.mp4"))
        assertTrue(feed.endReached)
    }
}
