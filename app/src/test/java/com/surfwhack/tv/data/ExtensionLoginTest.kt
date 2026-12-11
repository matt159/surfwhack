package com.surfwhack.tv.data

import androidx.test.core.app.ApplicationProvider
import com.surfwhack.tv.App
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** Extension logins (form + cookie, JSON + token), "robots": false, and requests to other hosts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExtensionLoginTest {
    private val server = MockWebServer()
    private val cdn = MockWebServer()
    private val http = OkHttpClient()
    private val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val loginBodies: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val app get() = ApplicationProvider.getApplicationContext<App>()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun html(body: String) = MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html><body>$body</body></html>")

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                requested += path
                val cookie = request.getHeader("Cookie").orEmpty()
                return when {
                    path == "/robots.txt" -> MockResponse().setBody("User-agent: *\nDisallow: /\n")
                    // forum: hidden token, then a form login that sets a cookie
                    path == "/login/" -> html("""<form><input type="hidden" name="_tok" value="T0K"></form>""")
                    path == "/login/do" && request.method == "POST" -> {
                        val body = request.body.readUtf8()
                        loginBodies += body
                        if ("pass=right" in body && "_tok=T0K" in body) html("<p>Welcome</p>").addHeader("Set-Cookie", "sid=abc; Path=/")
                        else html("""<div class="err">Wrong password</div>""")
                    }
                    path == "/members" -> if ("sid=abc" in cookie) html("""<div class="m" data-id="m1"><img src="/m1.jpg"></div>""")
                        else html("""<form id="login-form"></form>""")
                    // API: JSON login returning a token
                    path == "/api/login" -> {
                        val body = request.body.readUtf8()
                        loginBodies += body
                        if (body.contains("\"pass\":\"right\"")) json("""{"data": {"token": "TKN"}}""")
                        else MockResponse().setResponseCode(401)
                    }
                    path == "/api/feed" -> if (request.getHeader("Authorization") == "Bearer TKN") json("""{"items": [{"id": "f1", "img": "https://x.invalid/f1.jpg"}]}""")
                        else MockResponse().setResponseCode(401)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        cdn.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/robots.txt" -> MockResponse().setResponseCode(404)
                "/popular.json" -> json("""{"items": [{"id": "p1", "img": "https://x.invalid/p1.jpg"}]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        cdn.start()
    }

    @After
    fun stop() { server.shutdown(); cdn.shutdown() }

    private val base get() = server.url("/").toString().removeSuffix("/")

    private fun install(text: String): ExtensionProvider {
        val store = ExtensionStore(app, http)
        val spec = store.install(text, app.providers)
        return store.get(spec.id)!!.provider
    }

    private fun forum() = install("""{
        "id": "LOGINFORUM", "name": "Login forum", "prefix": "lf:", "type": "html", "baseUrl": "$base", "minIntervalMs": 250,
        "robots": false,
        "feeds": {"explore": {"url": "/members", "items": "div.m", "fields": {"id": "@data-id", "image": "img@src"}}},
        "login": {
          "type": "form", "url": "/login/do",
          "prefetch": {"url": "/login/", "fields": {"_tok": "input[name=_tok]@value"}},
          "fields": {"user": "{username}", "pass": "{password}", "remember": "=1"},
          "cookie": "sid", "error": ".err", "loggedOutWhen": "form#login-form"
        }
    }""")

    @Test
    fun formLoginWithCookie() = runBlocking {
        val p = forum()
        assertTrue(p.hasLogin)
        assertTrue(p.wantsLogin)
        assertFalse(p.isLoggedIn)

        // not logged in: the site shows its login form → asked to log in
        try { p.explore(SortMode.HOT, null); fail("no login needed?") } catch (e: ApiException) { assertTrue(e.message!!.contains("Log in")) }

        // wrong password: the page's error is shown
        try { p.logIn("me", "wrong"); fail("accepted a wrong password") } catch (e: ApiException) { assertEquals("Wrong password", e.message) }
        assertFalse(p.isLoggedIn)

        p.logIn("me", "right")
        assertTrue(p.isLoggedIn)
        assertFalse(p.wantsLogin)
        assertEquals("me", p.username)
        assertTrue(loginBodies.last().contains("_tok=T0K"))
        assertTrue(loginBodies.last().contains("remember=1"))

        // the cookie goes with requests (and robots.txt "Disallow: /" is ignored: "robots": false)
        assertEquals(listOf("lf:m1"), p.explore(SortMode.HOT, null).items.map { it.id })
        assertFalse("/robots.txt" in requested)

        // the login is remembered by a new store (next app start)
        app.providers.remove(p.id)
        val again = ExtensionStore(app, http).also { it.loadInstalled(app.providers) }.get("LOGINFORUM")!!.provider
        assertTrue(again.isLoggedIn)
        assertEquals(listOf("lf:m1"), again.explore(SortMode.HOT, null).items.map { it.id })

        again.logOut()
        assertFalse(again.isLoggedIn)
        try { again.explore(SortMode.HOT, null); fail("still logged in") } catch (_: ApiException) {}
    }

    @Test
    fun jsonLoginWithToken() = runBlocking {
        val p = install("""{
            "id": "LOGINAPI", "name": "Login API", "prefix": "la:", "baseUrl": "$base", "minIntervalMs": 250, "robots": false,
            "feeds": {"explore": {"url": "/api/feed", "items": "items", "fields": {"id": "id", "image": "img"}}},
            "login": {"url": "/api/login", "body": "json", "fields": {"user": "{username}", "pass": "{password}"},
                      "token": "data.token", "headers": {"Authorization": "Bearer {token}"}}
        }""")
        try { p.explore(SortMode.HOT, null); fail("401 ignored") } catch (e: ApiException) {
            assertEquals(401, e.status); assertTrue(e.message!!.contains("Log in"))
        }
        try { p.logIn("me", "nope"); fail("accepted") } catch (e: ApiException) { assertEquals(401, e.status) }
        p.logIn("me", "right")
        assertTrue(loginBodies.last().contains("\"user\":\"me\""))
        assertEquals(listOf("la:f1"), p.explore(SortMode.HOT, null).items.map { it.id })
    }

    @Test
    fun robotsObeyedByDefaultAndAnyHostAllowed() = runBlocking {
        val cdnUrl = cdn.url("/popular.json").toString().replace("localhost", "127.0.0.1")
        val p = install("""{
            "id": "ANYHOST", "name": "Any host", "prefix": "ah:", "baseUrl": "$base", "minIntervalMs": 250,
            "feeds": {"explore": {"url": "$cdnUrl", "items": "items", "fields": {"id": "id", "image": "img"}},
                      "search": {"url": "/api/feed", "items": "items", "fields": {"id": "id", "image": "img"}}}
        }""")
        // another host: fine (its robots.txt is missing = allowed)
        assertEquals(listOf("ah:p1"), p.explore(SortMode.HOT, null).items.map { it.id })
        // the main site's robots.txt disallows everything, and "robots" defaults to true
        try { p.search("x", SortMode.HOT, null); fail("robots.txt ignored") } catch (e: ApiException) { assertTrue(e.message!!.contains("robots.txt")) }
        assertFalse("/api/feed" in requested)
    }

    @Test
    fun loginSpecChecks() {
        fun rejects(why: String, login: String) = try {
            ExtensionSpec.parse("""{"id": "LCHECK", "name": "x", "baseUrl": "https://x.invalid",
                "feeds": {"explore": {"url": "/", "items": "a", "fields": {"id": "a", "image": "b"}}}, "login": $login}""")
            fail("accepted $login")
        } catch (e: ExtensionException) { assertTrue("${e.message} vs $why", e.message!!.contains(why)) }
        rejects("login.url", """{"fields": {"a": "{username}"}}""")
        rejects("login.fields", """{"url": "/l"}""")
        rejects("login.type", """{"type": "magic", "url": "/l"}""")
        rejects("doneUrl", """{"type": "web", "url": "/l"}""")
        rejects("login.token", """{"url": "/l", "fields": {"a": "b"}, "headers": {"Authorization": "Bearer {token}"}}""")
        val ok = ExtensionSpec.parse("""{"id": "LCHECK", "name": "x", "baseUrl": "https://x.invalid",
            "feeds": {"explore": {"url": "/", "items": "a", "fields": {"id": "a", "image": "b"}}},
            "login": {"type": "web", "url": "/login", "doneUrl": "/home", "optional": true}}""")
        assertEquals(LoginSpec.Type.WEB, ok.login!!.type)
        assertTrue(ok.login!!.optional)
        assertTrue(ok.obeyRobots)
    }
}
