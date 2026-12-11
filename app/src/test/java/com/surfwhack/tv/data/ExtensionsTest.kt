package com.surfwhack.tv.data

import androidx.test.core.app.ApplicationProvider
import com.surfwhack.tv.App
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/** Extension files: checking, the request engine (JSON and HTML), install/remove, and the repo's own files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExtensionsTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val app get() = ApplicationProvider.getApplicationContext<App>()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun html(body: String) = MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html><body>$body</body></html>")

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                requested += path
                return when {
                    path == "/robots.txt" -> MockResponse().setBody("User-agent: *\nDisallow: /private\n")
                    // JSON API
                    path == "/api/hot.json" -> json("""{"results": [
                        {"id": "a1", "type": "video", "files": {"mp4": "https://cdn.example.invalid/a1.mp4"}, "user": {"name": "Ann"}, "caption": "First"},
                        {"id": "a2", "type": "photo image", "files": {"jpg": "https://cdn.example.invalid/a 2.jpg"}, "caption": "Second"},
                        {"id": "a3", "type": "audio", "files": {"mp3": "x"}},
                        {"type": "video", "files": {"mp4": "no-id.mp4"}}
                    ]}""")
                    path.startsWith("/api/tag/cats?page=") -> {
                        val p = path.substringAfter("page=").toInt()
                        if (p <= 2) json("""{"results": [{"id": "c$p", "files": {"jpg": "https://cdn.example.invalid/c$p.jpg"}}]}""") else json("""{"results": []}""")
                    }
                    path == "/api/user/ann?cursor=" -> json("""{"items": [{"id": "u1", "mp4": "https://cdn.example.invalid/u1.mp4"}], "next": "XYZ"}""")
                    path == "/api/user/ann?cursor=XYZ" -> json("""{"items": [{"id": "u2", "mp4": "https://cdn.example.invalid/u2.mp4"}], "next": ""}""")
                    path == "/api/search?q=space%20cats" -> json("""[{"id": "s1", "mp4": "https://cdn.example.invalid/s1.mp4"}]""")
                    path == "/private/hot.json" -> json("""{"results": []}""")
                    // HTML forum
                    path == "/forums/" -> html("""
                        <div class="forum"><a class="t" href="/forums/pics.1/">Pictures</a><img src="/icons/pics.png"><p>All the pics</p></div>
                        <div class="forum"><a class="t" href="/forums/clips.2/">Clips</a></div>""")
                    path == "/forums/pics.1/" -> html("""
                        <div class="thread"><a class="title" href="/threads/sunsets.10/">Sunsets</a><img class="cover" src="/c/10.jpg"><span class="n">12 replies</span></div>
                        <div class="thread"><a class="title" href="/threads/lakes.11/">Lakes</a></div>
                        <a rel="next" href="/forums/pics.1/page-2">Next</a>""")
                    path == "/forums/pics.1/page-2" -> html("""<div class="thread"><a class="title" href="/threads/hills.12/">Hills</a></div>""")
                    path == "/threads/sunsets.10/" -> html("""
                        <article><img class="photo" data-id="p1" src="/att/p1.jpg"></article>
                        <article><video data-id="v1"><source src="/att/v1.mp4"></video></article>""")
                    path == "/latest" -> html("""<div class="att" data-id="x1"><a href="/att/x1.jpg">x</a></div>""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private val base get() = server.url("/").toString().removeSuffix("/")

    private fun jsonSpec(extra: String = "") = """{
        "schema": 1, "id": "JSONTEST", "name": "Json test", "prefix": "jt:", "type": "json",
        "baseUrl": "$base", "minIntervalMs": 250, "locked": false,
        "sort": {"NEW": "new", "default": "hot"},
        "feeds": {
          "explore": {"url": "/api/{sort}.json", "items": "results", "fields": {
             "id": "id", "kind": "type", "video": "files.mp4", "image": "files.jpg",
             "title": "caption", "creator": "{user.name|lower}", "creatorName": "user.name",
             "thumb": "https://thumbs.example.invalid/{id}/{files.jpg|url}.jpg"}},
          "group": {"url": "/api/tag/{group}?page={page}", "paging": {"type": "page", "start": 1}, "items": "results",
             "fields": {"id": "id", "image": "files.jpg"}},
          "creator": {"url": "/api/user/{creator}?cursor={cursor}", "paging": {"type": "cursor", "next": "next"}, "items": "items",
             "fields": {"id": "id", "video": "mp4"}},
          "search": {"url": "/api/search?q={query}", "items": "$", "fields": {"id": "id", "video": "mp4"}}
        },
        "groups": {"static": [{"id": "cats", "name": "Cats", "meta": "meow"}, {"id": "dogs"}]}
        $extra
    }"""

    private fun htmlSpec() = """{
        "id": "HTMLTEST", "name": "Html test", "prefix": "ht:", "type": "html", "baseUrl": "$base", "minIntervalMs": 250,
        "creatorNoun": "thread",
        "feeds": {
          "explore": {"url": "/latest", "items": "div.att", "fields": {"id": "@data-id", "image": "a@href"}},
          "group": {"url": "/forums/{group}/", "items": "div.none", "fields": {"id": "@id", "image": "img@src"}},
          "creator": {"url": "/threads/{creator}/", "items": "article img, article video", "paging": {"type": "nextUrl"},
             "fields": {"id": "@data-id", "image": "@src", "video": "source@src"}}
        },
        "groups": {"list": {"url": "/forums/", "items": "div.forum", "fields": {
             "id": {"value": "a.t@href", "regex": "/forums/([\\w.-]+)/"}, "name": "a.t", "image": "img@src", "meta": "p"}}},
        "browse": {"threads": {"url": "/forums/{group}/", "paging": {"type": "nextUrl"}, "items": "div.thread", "fields": {
             "id": {"value": "a.title@href", "regex": "/threads/([\\w.-]+)/"}, "title": "a.title", "image": "img.cover@src",
             "meta": {"value": "span.n", "regex": "(\\d+)"}}}}
    }"""

    private fun install(text: String): ExtensionProvider {
        val store = ExtensionStore(app, http)
        val spec = store.install(text, app.providers)
        return store.get(spec.id)!!.provider
    }

    private fun rejects(why: String, text: String) {
        try {
            ExtensionSpec.parse(text)
            fail("accepted: $text")
        } catch (e: ExtensionException) {
            assertTrue("\"${e.message}\" should mention $why", e.message!!.contains(why))
        }
    }

    // ---- checking files -------------------------------------------------------------------

    @Test
    fun badFilesAreExplained() {
        val ok = JSONObject(jsonSpec())
        fun with(k: String, v: Any?) = JSONObject(ok.toString()).apply { if (v == null) remove(k) else put(k, v) }.toString()
        ExtensionSpec.parse(ok.toString())
        rejects("not valid JSON", "{nope")
        rejects("newer version", with("schema", 99))
        rejects("\"id\"", with("id", null))
        rejects("\"id\" must be", with("id", "lower"))
        rejects("\"prefix\"", with("prefix", "TOOLONGX:"))
        rejects("https", with("baseUrl", "http://example.com"))
        rejects("\"type\"", with("type", "xml"))
        rejects("\"feeds\"", with("feeds", null))
        rejects("feeds.explore", with("feeds", JSONObject("""{"group": {"url": "/x", "items": "a", "fields": {"id": "a", "image": "b"}}}""")))
        rejects("\"video\" or \"image\"", with("feeds", JSONObject("""{"explore": {"url": "/x", "items": "a", "fields": {"id": "a"}}}""")))
        rejects("fields.id", with("feeds", JSONObject("""{"explore": {"url": "/x", "items": "a", "fields": {"image": "a"}}}""")))
        rejects("paging.type", with("feeds", JSONObject("""{"explore": {"url": "/x", "items": "a", "paging": {"type": "x"}, "fields": {"id": "a", "image": "b"}}}""")))
        rejects("regex", with("feeds", JSONObject("""{"explore": {"url": "/x", "items": "a", "fields": {"id": {"value": "a", "regex": "("}, "image": "b"}}}""")))
        rejects("feeds.creator", JSONObject(htmlSpec()).apply { getJSONObject("feeds").remove("creator") }.toString())
        // http is fine on this device only
        assertEquals("http://localhost", ExtensionSpec.parse(with("baseUrl", "http://localhost")).baseUrl)
    }

    @Test
    fun theReposExtensionsAreValid() {
        val dir = listOf(File("../extensions"), File("extensions")).first { it.isDirectory }
        val files = dir.listFiles { f -> f.name.endsWith(".json") }!!
        assertTrue(files.isNotEmpty())
        val ids = HashSet<String>()
        files.forEach { f ->
            val spec = try { ExtensionSpec.parse(f.readText()) } catch (e: ExtensionException) { throw AssertionError("${f.name}: ${e.message}") }
            assertTrue("${f.name}: duplicate id", ids.add(spec.id))
            assertTrue("${f.name}: must use https", spec.baseUrl.startsWith("https://"))
        }
        val nasa = ExtensionSpec.parse(File(dir, "nasa.json").readText())
        assertEquals("NASA", nasa.id)
        assertFalse(nasa.locked)
        assertEquals("popular", nasa.sort["default"])
    }

    // ---- templates, paths, selectors ------------------------------------------------------

    @Test
    fun fillAndEval() {
        assertEquals("/s?q=a%20b%26c&p=2&x={missing}", ExtensionProvider.fill("/s?q={query}&p={page}&x={missing}", mapOf("query" to "a b&c", "page" to "2")))
        val data = mapOf("id" to "Ab 1", "name" to "  Jo ", "path" to "\$x\\y")
        val read = { e: String -> data[e] }
        fun f(expr: String, regex: String? = null) = ExtensionProvider.eval(ExtensionSpec.Field(expr, regex?.let(::Regex)), read)
        assertEquals("Ab 1", f("id"))
        assertEquals("=literal", f("==literal"))
        assertEquals("video", f("=video"))
        assertEquals("https://x/Ab%201/ab 1/AB 1/Jo", f("https://x/{id|url}/{id|lower}/{ id | upper }/{name|trim}"))
        assertEquals("p-\$x\\y", f("p-{path}"))      // replacement text is literal
        assertNull(f("a/{nope}/b"))                    // a missing part = missing field
        assertNull(f("nope"))
        assertEquals("1", f("id", "(\\d+)"))
        assertEquals("Ab", f("id", "[A-Z][a-z]"))    // no group: the whole match
        assertNull(f("id", "zzz"))
    }

    @Test
    fun jsonPaths() {
        val o = JSONObject("""{"a": {"b": [{"c": 1}, {"c": "two"}], "n": null}, "t": true}""")
        assertEquals("1", JsonPaths.text(o, "a.b.0.c"))
        assertEquals("two", JsonPaths.text(o, "\$.a.b.1.c"))
        assertEquals("true", JsonPaths.text(o, "t"))
        assertNull(JsonPaths.text(o, "a.b.2.c"))
        assertNull(JsonPaths.text(o, "a.n"))
        assertNull(JsonPaths.text(o, "a.b.x"))
        assertTrue(JsonPaths.get(o, "$") === o)
    }

    @Test
    fun htmlFields() {
        val doc = Jsoup.parse("""<div id="r" data-id="7"> Hello <a class="l" href="/p/1">Link</a><img src="i.jpg" alt="Alt"></div>""", "https://site.invalid/dir/")
        val el = doc.getElementById("r")!!
        assertEquals("Link", HtmlFields.text(el, "a.l"))
        assertEquals("https://site.invalid/p/1", HtmlFields.text(el, "a.l@href"))
        assertEquals("https://site.invalid/dir/i.jpg", HtmlFields.text(el, "img@src"))
        assertEquals("Alt", HtmlFields.text(el, "img@alt"))
        assertEquals("7", HtmlFields.text(el, "@data-id"))
        assertEquals("Hello Link", HtmlFields.text(el, "."))
        assertNull(HtmlFields.text(el, "span"))
        assertNull(HtmlFields.text(el, "@nope"))
    }

    // ---- a JSON API end to end ------------------------------------------------------------

    @Test
    fun jsonExtensionFeeds() = runBlocking {
        val p = install(jsonSpec())
        assertEquals(p.id, ProviderId.find("JSONTEST"))
        assertEquals("Json test", p.id.label)
        assertFalse(p.id.locked)
        assertTrue(app.providers.has(p.id))

        val explore = p.explore(SortMode.HOT, null)
        assertEquals(listOf("jt:a1", "jt:a2"), explore.items.map { it.id })   // audio and id-less results skipped
        val (a1, a2) = explore.items
        assertEquals(MediaKind.VIDEO, a1.kind)
        assertEquals("https://cdn.example.invalid/a1.mp4", a1.hdUrl)
        assertEquals("ann", a1.creator)
        assertEquals("Ann", a1.creatorName)
        assertEquals("First", a1.title)
        assertEquals("", a1.thumb)                                              // template part missing
        assertEquals(MediaKind.IMAGE, a2.kind)
        assertEquals("https://thumbs.example.invalid/a2/https%3A%2F%2Fcdn.example.invalid%2Fa%202.jpg.jpg", a2.thumb)
        assertNull(explore.next)
        assertTrue("/api/hot.json" in requested)

        // page paging stops at the first empty page
        val g1 = p.group("cats", SortMode.HOT, null)
        assertEquals(listOf("jt:c1"), g1.items.map { it.id })
        val g2 = p.group("cats", SortMode.HOT, g1.next)
        assertEquals(listOf("jt:c2"), g2.items.map { it.id })
        val g3 = p.group("cats", SortMode.HOT, g2.next)
        assertTrue(g3.items.isEmpty()); assertNull(g3.next)

        // cursor paging
        val c1 = p.creator("ann", SortMode.HOT, null)
        assertEquals("XYZ", c1.next)
        val c2 = p.creator("ann", SortMode.HOT, c1.next)
        assertEquals(listOf("jt:u2"), c2.items.map { it.id }); assertNull(c2.next)

        // search with a bare list as the response ("items": "$") and an encoded query
        assertEquals(listOf("jt:s1"), p.search("space cats", SortMode.HOT, null).items.map { it.id })

        // static groups, with labels; browse without threads = group tiles opening galleries
        val groups = p.listGroups(null).items
        assertEquals(listOf("Cats", "dogs"), groups.map { it.name })
        assertEquals("meow", groups[0].meta)
        val level = p.browse("", 1)
        assertEquals(2, level.nodes.size)
        assertNotNull(level.nodes[0].feed)
        assertEquals(listOf("Cats"), p.findGroups("ca", null).items.map { it.name })
    }

    @Test
    fun robotsTxtIsObeyed() = runBlocking {
        val p = install(jsonSpec().replace("/api/{sort}.json", "/private/{sort}.json"))
        try {
            p.explore(SortMode.HOT, null)
            fail("robots.txt ignored")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("robots.txt"))
        }
        assertFalse(requested.any { it.startsWith("/private") })
    }

    // ---- an HTML forum: groups → threads → gallery ----------------------------------------

    @Test
    fun htmlExtensionBrowse() = runBlocking {
        val p = install(htmlSpec())
        assertTrue(p.id.locked)                                   // locked by default
        assertEquals(listOf("ht:x1"), p.explore(SortMode.HOT, null).items.map { it.id })
        assertEquals("$base/att/x1.jpg", p.explore(SortMode.HOT, null).items[0].hdUrl)

        val forums = p.browse("", 1).nodes
        assertEquals(listOf("Pictures", "Clips"), forums.map { it.title })
        assertEquals("group:pics.1", forums[0].path)
        assertEquals("$base/icons/pics.png", forums[0].image)
        assertEquals("All the pics", forums[0].subtitle)

        val threads1 = p.browse("group:pics.1", 1)
        assertEquals(listOf("▶  Everything in pics.1", "Sunsets", "Lakes"), threads1.nodes.map { it.title })
        assertEquals("12", threads1.nodes[1].subtitle)
        assertEquals("$base/c/10.jpg", threads1.nodes[1].image)
        assertEquals(FeedSource.Creator("sunsets.10", p.id), threads1.nodes[1].feed)
        assertEquals(2, threads1.nextPage)
        val threads2 = p.browse("group:pics.1", 2)
        assertEquals(listOf("Hills"), threads2.nodes.map { it.title })
        assertNull(threads2.nextPage)

        // the thread's gallery: pictures and videos
        val gallery = p.creator("sunsets.10", SortMode.HOT, null).items
        assertEquals(listOf("ht:p1", "ht:v1"), gallery.map { it.id })
        assertEquals(MediaKind.IMAGE, gallery[0].kind)
        assertEquals("$base/att/p1.jpg", gallery[0].hdUrl)
        assertEquals(MediaKind.VIDEO, gallery[1].kind)
        assertEquals("$base/att/v1.mp4", gallery[1].hdUrl)
    }

    // ---- installing ----------------------------------------------------------------------

    @Test
    fun installSurvivesRestartAndRemoves() {
        val store = ExtensionStore(app, http)
        val spec = store.install(jsonSpec(), app.providers)
        // a fresh store (the next app start) loads it from disk
        val providers = app.providers
        providers.remove(spec.let { ProviderId.find(it.id)!! })
        val again = ExtensionStore(app, http)
        again.loadInstalled(providers)
        assertNotNull(again.get("JSONTEST"))
        assertTrue(providers.has(ProviderId.find("JSONTEST")!!))

        // an update keeps the same id; a prefix change is refused
        again.install(jsonSpec().replace("\"schema\": 1,", "\"schema\": 1, \"version\": 2,"), providers)
        assertEquals(2, again.get("JSONTEST")!!.spec.version)
        try {
            again.install(jsonSpec().replace("\"jt:\"", "\"jx:\""), providers)
            fail("prefix change accepted")
        } catch (_: ExtensionException) {}
        // built-in ids can't be taken over
        try {
            again.install(jsonSpec().replace("\"JSONTEST\"", "\"FOURCHAN\""), providers)
            fail("built-in replaced")
        } catch (_: ExtensionException) {}

        app.prefs.provider = ProviderId.find("JSONTEST")!!
        again.uninstall("JSONTEST", providers, app.prefs)
        assertFalse(providers.has(ProviderId.find("JSONTEST")!!))
        assertEquals(ProviderId.REDGIFS, app.prefs.provider)
        assertNull(ExtensionStore(app, http).apply { loadInstalled(providers) }.get("JSONTEST"))
    }
}
