package com.surfwhack.tv.data

import androidx.test.core.app.ApplicationProvider
import com.surfwhack.tv.App
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** The extension engine: expressions, templates, detail pages, steps, POST bodies, each, paging, retries, rendering, media headers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExtensionEngineTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val app get() = ApplicationProvider.getApplicationContext<App>()
    private val busyOnce = AtomicInteger(0)
    private var postBody = ""
    private var postToken: String? = null
    private var mediaReferer: String? = null
    private var detailReferer: String? = null

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun html(body: String) = MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html><body>$body</body></html>")

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                requested += path
                return when {
                    path == "/robots.txt" -> MockResponse().setResponseCode(404)
                    // An album page whose file list is JSON in the page
                    path == "/album/a1" -> html("""
                        <h1>Holiday</h1>
                        <script id="__NEXT_DATA__" type="application/json">{"props": {"album": {"title": "Holiday",
                          "files": [{"id": "f1", "page": "/f/1", "thumb": "/t/1.jpg"}, {"id": "f2", "page": "/f/2", "thumb": "/t/2.jpg"}]}}}</script>""")
                    // Each file's page: the playable link, in one of two layouts
                    path == "/f/1" -> html("""<h1>Beach</h1><video><source src="https://cdn.example.invalid/f1.mp4?sig=abc"></video>""")
                    path == "/f/2" -> html("""<h1>Hills</h1><a class="dl" href="https://cdn.example.invalid/f2.mp4?sig=def">Download</a>""")
                    // Steps: a token in an inline script, then a POSTed JSON search
                    path == "/search-page" -> html("""<script>window.cfg = {apiToken: 'TOK123', other: 1};</script>""")
                    path == "/api/search" -> {
                        postBody = request.body.readUtf8()
                        postToken = request.getHeader("X-Token")
                        json("""{"items": [{"id": "s1", "url": "https://cdn.example.invalid/s1.jpg"}]}""")
                    }
                    // Posts with several media each, offset paging
                    path.startsWith("/api/posts?offset=") -> {
                        val off = path.substringAfter("offset=").toInt()
                        if (off == 0) json("""{"posts": [
                            {"id": "p1", "title": "Two pics", "media": [{"url": "https://cdn.example.invalid/a.jpg"}, {"url": "https://cdn.example.invalid/b.jpg"}]},
                            {"id": "p2", "title": "One clip", "media": [{"id": "m9", "url": "https://cdn.example.invalid/c.mp4", "type": "video"}]}]}""")
                        else json("""{"posts": []}""")
                    }
                    // Busy once, then fine
                    path == "/api/busy" -> if (busyOnce.getAndIncrement() == 0) MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                        else json("""{"items": [{"id": "b1", "url": "https://cdn.example.invalid/b1.jpg"}]}""")
                    // A video site: a listing, then one page per video with the link in its player's setup
                    path == "/latest" -> html(listOf("101" to "Sunset", "102" to "Waves", "103" to "Gallery").joinToString("") { (id, t) ->
                        """<div class="item" data-id="$id"><a href="/videos/$id/x/"><img src="/t/$id.jpg"></a><span class="title">$t</span></div>""" })
                    path.startsWith("/videos/") -> {
                        detailReferer = request.getHeader("Referer")
                        when (path) {
                            "/videos/101/" -> html("""<script>var site = {name: 'x'};</script>
                                <script>var flashvars = { video_id: '101', video_url: 'https://cdn.example.invalid/101_480.mp4', video_alt_url: 'https://cdn.example.invalid/101_720.mp4', duration: 61 };</script>""")
                            "/videos/102/" -> html("""<script>var a = 1;</script>
                                <script>player.setup(cfg); /* video_alt_url: 'https://cdn.example.invalid/102.mp4?expires=1000000000' */</script>""")
                            else -> html("<h1>Pictures only</h1>")
                        }
                    }
                    path == "/media/x.jpg" -> { mediaReferer = request.getHeader("Referer"); MockResponse().setBody("img") }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private val base get() = server.url("/").toString().removeSuffix("/")

    private fun install(text: String, renderer: PageRenderer? = null): ExtensionProvider {
        val store = ExtensionStore(app, http)
        store.renderer = renderer
        val spec = store.install(text, app.providers)
        return store.get(spec.id)!!.provider
    }

    // ---- expressions and templates ----------------------------------------------------------

    @Test
    fun jsonInsidePages() {
        val doc = Jsoup.parse("""<html><body>
            <div id="d" data-props='{"files": [{"url": "u1"}, {"url": "u2"}]}'></div>
            <script id="__NEXT_DATA__">{"props": {"n": 5, "list": ["a", "b"]}}</script>
            <script>var player = {sources: [{src: 'https://x.invalid/v.mp4'}]}; previewThumbUrls: ["t1", "t2"]</script>
            </body></html>""", "https://site.invalid/")
        assertEquals("5", Exprs.text(doc, "script#__NEXT_DATA__@json:props.n"))
        assertEquals("b", Exprs.text(doc, "script#__NEXT_DATA__@json:props.list.1"))
        assertEquals("u2", Exprs.text(doc, "#d@data-props@json:files.1.url"))
        assertEquals("https://x.invalid/v.mp4", Exprs.text(doc, "script:not([id])@js:player.sources.0.src"))
        assertEquals("t2", Exprs.text(doc, "script:not([id])@js:previewThumbUrls.1"))
        // every script is tried, not just the first
        assertEquals("t1", Exprs.text(doc, "script@js:previewThumbUrls.0"))
        assertEquals(2, Exprs.list(doc, "#d@data-props@json:files").size)
        assertNull(Exprs.text(doc, "script#__NEXT_DATA__@json:props.missing"))
        // a JSON string holding JSON
        val o = JSONObject("""{"payload": "{\"items\": [1, 2, 3]}"}""")
        assertEquals("3", Exprs.text(o, "payload@json:items.2"))
        assertEquals(3, Exprs.list(o, "payload@json:items").size)
    }

    @Test
    fun templateFilters() {
        val vars = mapOf("t" to "abc", "msg" to "The quick brown fox jumps over the lazy dog", "n" to "3", "s" to "  Hi There ")
        fun f(t: String) = Templates.fill(t, { vars[it] })
        assertEquals("aGVsbG8=", Templates.fill("{x|base64}", { if (it == "x") "hello" else null }))
        assertEquals("hello", Templates.fill("{x|unbase64}", { if (it == "x") "aGVsbG8=" else null }))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", f("{t|sha256}"))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", f("{msg|hmac_sha256:key}"))
        assertEquals("48", f("{n|sub:1|mul:24}"))
        assertEquals("1.5", f("{n|div:2}"))
        assertEquals("hi-there", f("{s|trim|lower|replace: :-}"))
        assertEquals("x-fallback", f("x-{nope|default:fallback}"))
        assertNull(f("x-{nope}"))
        assertEquals("\"abc\"", f("{t|json}"))
        assertEquals("a%20b", Templates.fill("{q}", { "a b" }, encode = true))
        assertEquals("a b", Templates.fill("{q|raw}", { "a b" }, encode = true))
        assertEquals(3L, Templates.typed("{n|int}", { vars[it] }))
        assertEquals(true, Templates.typed("{b|bool}", { "true" }))
    }

    @Test
    fun fieldsFallbacksGroupsAndParents() {
        val spec = ExtensionSpec.parse("""{"id": "SCOPE", "name": "x", "baseUrl": "https://x.invalid",
            "feeds": {"explore": {"url": "/", "items": "a", "fields": {
              "id": {"value": "link", "regex": "/v/(\\w+)/(\\d+)"},
              "video": ["missing.one", "also.missing", "src"],
              "image": ["nothing", "=https://fixed.invalid/p.jpg"],
              "thumb": "https://t.invalid/{${'$'}id.1}/{${'$'}id.2}.jpg",
              "title": "^name"
            }}}}""")
        val fields = spec.explore.fields
        val parent = FieldScope(JSONObject("""{"name": "Parent"}"""), emptyMap(), emptyMap())
        val s = FieldScope(JSONObject("""{"link": "https://x.invalid/v/abc/42", "src": "v.mp4"}"""), emptyMap(), fields, parent)
        assertEquals("abc", s.field("id"))
        assertEquals("v.mp4", s.field("video"))
        assertEquals("https://fixed.invalid/p.jpg", s.field("image"))
        assertEquals("https://t.invalid/abc/42.jpg", s.field("thumb"))
        assertEquals("Parent", s.field("title"))
    }

    // ---- detail pages: album → files → each file's page → signed link ------------------------

    @Test
    fun detailPagesAreLazyAndCached() = runBlocking {
        val p = install("""{
            "schema": 2, "id": "ALBUMS", "name": "Albums", "prefix": "al:", "type": "html", "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
            "mediaHeaders": {"X-App": "surfwhack"},
            "feeds": {
              "explore": {"url": "/album/a1", "items": "script#__NEXT_DATA__@json:props.album.files",
                 "fields": {"id": "id", "url": "page", "thumb": "{baseUrl}{thumb}", "title": "^h1"}},
              "group": {"url": "/album/{group}", "items": "script#__NEXT_DATA__@json:props.album.files", "fields": {"id": "id", "url": "page"}}
            },
            "detail": {
              "url": "{${'$'}url}",
              "fields": {"video": ["video source@src", "a.dl@href"], "title": "h1"},
              "mediaHeaders": {"Referer": "{pageUrl}"}
            }
        }""")
        val items = p.explore(SortMode.HOT, null).items
        assertEquals(listOf("al:f1", "al:f2"), items.map { it.id })
        assertEquals(listOf("/album/a1"), requested.filter { !it.startsWith("/robots") }) // lazy: no file pages yet
        val f1 = items[0]
        assertTrue(f1.needsResolve)
        assertEquals(MediaKind.VIDEO, f1.kind)                    // guessed from detail.fields
        assertEquals("$base/f/1", f1.detailUrl)
        assertEquals("$base/t/1.jpg", f1.thumb)
        assertNull(p.resolvedNow(f1))

        val r1 = p.resolve(f1)
        assertFalse(r1.needsResolve)
        assertEquals("https://cdn.example.invalid/f1.mp4?sig=abc", r1.hdUrl)
        assertEquals("Beach", r1.title)
        assertEquals("$base/f/1", r1.headers["Referer"])
        assertEquals("surfwhack", r1.headers["X-App"])
        assertEquals("$base/f/1", MediaHeaders.forUrl(r1.hdUrl)!!["Referer"])
        // second layout, via the fallback
        assertEquals("https://cdn.example.invalid/f2.mp4?sig=def", p.resolve(items[1]).hdUrl)

        // cached: no second request
        val before = requested.count { it == "/f/1" }
        assertNotNull(p.resolvedNow(f1))
        p.resolve(f1)
        assertEquals(before, requested.count { it == "/f/1" })

        // favourites keep the detail page
        val saved = MediaItem.fromJson(f1.toJson())
        assertEquals(f1.detailUrl, saved.detailUrl)
    }

    // ---- per-feed detail: {id}, lazy, cacheTtl, merging, headers ----------------------------

    private fun videoSite(id: String, lazy: Boolean, listImage: Boolean) = install("""{
        "schema": 2, "id": "$id", "name": "Videos", "type": "html", "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
        "feeds": {
          "explore": {
            "url": "/latest", "items": "div.item",
            "fields": {"id": "@data-id", "title": "span.title"${if (listImage) ", \"image\": \"img@src\"" else ""}},
            "detail": {
              "url": "/videos/{id}/",
              "headers": {"Referer": "{baseUrl}/latest"},
              "fields": {
                "video": ["script@js:flashvars.video_alt_url", "script@js:flashvars.video_url",
                          {"value": "script@html", "regex": "video_alt_url:\\s*'([^']+)'"}, "meta[property='og:video']@content"],
                "duration": "script@js:flashvars.duration"
              },
              "lazy": $lazy,
              "cacheTtl": "session"
            }
          }
        }
    }""")

    @Test
    fun perFeedDetailPages() = runBlocking {
        val p = videoSite("KVS", lazy = true, listImage = true)
        val items = p.explore(SortMode.HOT, null).items
        assertEquals(listOf("Sunset", "Waves", "Gallery"), items.map { it.title })
        assertTrue(requested.none { it.startsWith("/videos/") })   // lazy
        assertTrue(items.all { it.needsResolve })
        assertEquals("$base/videos/101/", items[0].detailUrl)       // {id} = the item's id field
        assertEquals("feeds.explore", items[0].detailVia)
        assertEquals("feeds.explore", MediaItem.fromJson(items[0].toJson()).detailVia)

        // flashvars in the second script; the better quality first
        val r1 = p.resolve(items[0])
        assertEquals(MediaKind.VIDEO, r1.kind)
        assertEquals("https://cdn.example.invalid/101_720.mp4", r1.hdUrl)
        assertEquals(61f, r1.durationSec)
        assertEquals("Sunset", r1.title)                            // the listing's, kept
        assertEquals("$base/latest", detailReferer)                 // the detail request's header...
        assertEquals("$base/latest", r1.headers["Referer"])         // ...goes with the video too
        // cached for the session
        p.resolve(items[0])
        assertEquals(1, requested.count { it == "/videos/101/" })

        // not JSON: the regex fallback over every script
        val r2 = p.resolve(items[1])
        assertEquals("https://cdn.example.invalid/102.mp4?expires=1000000000", r2.hdUrl)
        assertNull(p.resolvedNow(items[1]))                         // its signed link has expired: not kept

        // no video on the page: the listing's picture stands
        val r3 = p.resolve(items[2])
        assertEquals(MediaKind.IMAGE, r3.kind)
        assertEquals("$base/t/103.jpg", r3.hdUrl)
        assertFalse(r3.needsResolve)
    }

    @Test
    fun eagerDetailPages() = runBlocking {
        val p = videoSite("KVSNOW", lazy = false, listImage = false)
        val items = p.explore(SortMode.HOT, null).items
        assertTrue(requested.contains("/videos/101/"))
        assertEquals("https://cdn.example.invalid/101_720.mp4", items[0].hdUrl)
        assertFalse(items[0].needsResolve)
        // the third page has nothing and the listing had no picture: left to try again when played
        assertTrue(items[2].needsResolve)
    }

    @Test
    fun signedLinksSayWhenTheyExpire() {
        assertEquals(1_700_000_000_000L, ExtensionProvider.signedUntil("https://cdn.invalid/v.mp4?e=1700000000&h=abc"))
        assertEquals(1_700_000_000_123L, ExtensionProvider.signedUntil("https://cdn.invalid/v.mp4?Expires=1700000000123"))
        assertNull(ExtensionProvider.signedUntil("https://cdn.invalid/v.mp4?e=12"))
        assertNull(ExtensionProvider.signedUntil("https://cdn.invalid/v.mp4"))
    }

    // ---- steps + POST JSON body + headers ----------------------------------------------------

    @Test
    fun stepsThenPostedSearch() = runBlocking {
        val p = install("""{
            "schema": 2, "id": "POSTS", "name": "Posts", "prefix": "po:", "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
            "feeds": {
              "explore": {"url": "/api/busy", "items": "items", "fields": {"id": "id", "image": "url"}},
              "search": {
                "steps": [{"url": "/search-page", "extract": {"token": "script@js:apiToken"}}],
                "url": "/api/search", "method": "POST",
                "headers": {"X-Token": "{token}"},
                "body": {"q": "{query}", "page": "{page|int}", "opts": {"safe": false}},
                "paging": {"type": "page"},
                "items": "items", "fields": {"id": "id", "image": "url"}
              }
            }
        }""")
        assertEquals(listOf("po:s1"), p.search("red cars", SortMode.HOT, null).items.map { it.id })
        assertEquals("TOK123", postToken)
        val body = JSONObject(postBody)
        assertEquals("red cars", body.getString("q"))
        assertEquals(1, body.getInt("page"))
        assertTrue(body.get("page") is Number)
        assertFalse(body.getJSONObject("opts").getBoolean("safe"))
        // the step is cached for the next page
        p.search("red cars", SortMode.HOT, "2")
        assertEquals(1, requested.count { it == "/search-page" })

        // 429 with Retry-After is retried
        assertEquals(listOf("po:b1"), p.explore(SortMode.HOT, null).items.map { it.id })
        assertEquals(2, requested.count { it == "/api/busy" })
    }

    // ---- several media per result ("each") and offset paging ---------------------------------

    @Test
    fun eachAndOffsetPaging() = runBlocking {
        val p = install("""{
            "schema": 2, "id": "CAROUSEL", "name": "Carousel", "prefix": "ca:", "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
            "feeds": {"explore": {
              "url": "/api/posts?offset={offset}", "paging": {"type": "offset", "start": 0, "step": 2},
              "items": "posts", "each": "media",
              "fields": {"id": "id", "kind": "type", "video": "url", "image": "url", "title": "^title"}
            }}
        }""")
        val page = p.explore(SortMode.HOT, null)
        assertEquals(listOf("ca:p1#0", "ca:p1#1", "ca:m9"), page.items.map { it.id })
        assertEquals(listOf("Two pics", "Two pics", "One clip"), page.items.map { it.title })
        assertEquals(MediaKind.VIDEO, page.items[2].kind)
        assertEquals("2", page.next)
        val page2 = p.explore(SortMode.HOT, page.next)
        assertTrue(page2.items.isEmpty())
        assertNull(page2.next)
    }

    // ---- rendering ---------------------------------------------------------------------------

    @Test
    fun renderedDetailPages() = runBlocking {
        var rendered: String? = null
        var spec: RenderSpec? = null
        val renderer = object : PageRenderer {
            override suspend fun render(url: String, headers: Map<String, String>, cookies: String?, spec0: RenderSpec): Pair<String, String> {
                rendered = url; spec = spec0
                return url to """<html><body><a class="download" href="https://cdn.example.invalid/r.mp4">Get</a></body></html>"""
            }
        }
        val p = install("""{
            "schema": 2, "id": "RENDERS", "name": "Renders", "prefix": "re:", "type": "html", "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
            "feeds": {"explore": {"url": "/album/a1", "items": "script#__NEXT_DATA__@json:props.album.files", "fields": {"id": "id", "url": "page"}}},
            "detail": {"render": {"waitFor": "a.download", "click": "button.get"}, "fields": {"video": "a.download@href"}}
        }""", renderer)
        assertTrue(p.spec.renders)
        val item = p.explore(SortMode.HOT, null).items.first()
        assertEquals("https://cdn.example.invalid/r.mp4", p.resolve(item).hdUrl)
        assertEquals("$base/f/1", rendered)
        assertEquals("a.download", spec!!.waitFor)
        assertEquals("button.get", spec!!.click)
        assertFalse("/f/1" in requested) // the browser view loaded it, not a plain request
    }

    // ---- media headers reach the player / image loader ---------------------------------------

    @Test
    fun mediaHeadersAreSent() {
        val url = server.url("/media/x.jpg").toString()
        MediaItem(id = "t:1", creator = "", title = "", niches = emptyList(), kind = MediaKind.IMAGE, hdUrl = url, sdUrl = url,
            thumb = "", poster = "", width = 0, height = 0, hasAudio = false, durationSec = 0f, headers = mapOf("Referer" to "https://site.invalid/p"))
        val client = OkHttpClient.Builder().addInterceptor(MediaHeaders.interceptor).build()
        client.newCall(Request.Builder().url(url).build()).execute().close()
        assertEquals("https://site.invalid/p", mediaReferer)
    }

    @Test
    fun newSpecChecks() {
        fun rejects(why: String, extra: String) = try {
            ExtensionSpec.parse("""{"id": "CHK", "name": "x", "baseUrl": "https://x.invalid", $extra}""")
            org.junit.Assert.fail("accepted $extra")
        } catch (e: ExtensionException) { assertTrue("${e.message} vs $why", e.message!!.contains(why)) }
        val explore = """"feeds": {"explore": {"url": "/", "items": "a", "fields": {"id": "a"}}}"""
        rejects("detail.fields", "$explore, \"detail\": {\"fields\": {\"title\": \"h1\"}}")
        rejects("\"video\" or \"image\"", explore)
        rejects("method", """"feeds": {"explore": {"url": "/", "method": "FETCH", "items": "a", "fields": {"id": "a", "image": "b"}}}""")
        rejects("extract", """"feeds": {"explore": {"url": "/", "steps": [{"url": "/t"}], "items": "a", "fields": {"id": "a", "image": "b"}}}""")
        rejects("render", """"feeds": {"explore": {"url": "/", "render": "yes", "items": "a", "fields": {"id": "a", "image": "b"}}}""")
        rejects("paging.type", """"feeds": {"explore": {"url": "/", "paging": {"type": "x"}, "items": "a", "fields": {"id": "a", "image": "b"}}}""")
        // with a detail page, feeds don't need video/image
        assertNotNull(ExtensionSpec.parse("""{"id": "CHK", "name": "x", "baseUrl": "https://x.invalid", $explore,
            "detail": {"fields": {"video": "video@src"}}}""").detail)
        // ...nor with their own
        val own = ExtensionSpec.parse("""{"id": "CHK", "name": "x", "baseUrl": "https://x.invalid", "feeds": {"explore": {"url": "/", "items": "a",
            "fields": {"id": "a"}, "detail": {"url": "/v/{id}", "fields": {"video": "video@src"}, "cacheTtl": 90}}}}""")
        assertEquals(90_000L, own.explore.detail!!.cacheTtlMs)
        assertTrue(own.explore.detail!!.always && own.explore.detail!!.lazy)
        assertEquals(own.explore.detail, own.detailFor("feeds.explore"))
        rejects("cacheTtl", """"feeds": {"explore": {"url": "/", "items": "a", "fields": {"id": "a"}, "detail": {"fields": {"video": "v"}, "cacheTtl": "soon"}}}""")
        rejects("feeds.explore.detail.fields", """"feeds": {"explore": {"url": "/", "items": "a", "fields": {"id": "a"}, "detail": {"fields": {"title": "h1"}}}}""")
    }
}
