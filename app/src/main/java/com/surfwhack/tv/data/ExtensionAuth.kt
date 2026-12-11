package com.surfwhack.tv.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup

/*
 * Logging in to an extension's site (see "login" in extensions/README.md).
 *
 * The user's password is only ever sent to the site, over https, when they log in: it is never
 * saved. What is saved, per extension, is what the site hands back: its cookies (in a
 * [SavedCookieJar]) and/or a token, plus the username to show in the menu.
 */

/** "login" in an extension file. */
class LoginSpec(
    val type: Type,
    /** FORM: where the username and password are sent. WEB: the page opened for the user. */
    val url: String,
    /** FORM: "form" (url-encoded) or "json". */
    val jsonBody: Boolean,
    /** FORM: the body; values may use {username}, {password} and [prefetch] names. */
    val fields: Map<String, String>,
    /** FORM: a page read first for hidden values (e.g. a CSRF token): name → selector or JSON path. */
    val prefetchUrl: String?,
    val prefetch: Map<String, String>,
    /** JSON path to a token in the login response. */
    val token: String?,
    /** Headers sent once logged in; values may use {token}. */
    val headers: Map<String, String>,
    /** The cookie that means "logged in". */
    val cookie: String?,
    /** WEB: logged in once the page's address matches this. */
    val doneUrl: Regex?,
    /** FORM: in the login response, a selector / JSON path whose presence means it failed (its text is shown). */
    val error: String?,
    /** In any feed response, a selector / JSON path whose presence means the login has expired. */
    val loggedOutWhen: String?,
    /** If true, the app offers the login but doesn't ask for it. */
    val optional: Boolean,
    val usernameLabel: String,
    val passwordLabel: String,
    /** Shown on the login screen, e.g. "Use your forum account". */
    val message: String,
) {
    enum class Type { FORM, WEB }

    companion object {
        fun parse(o: JSONObject, fail: (String) -> Nothing): LoginSpec {
            fun map(k: String) = o.optJSONObject(k)?.let { m -> m.keys().asSequence().associateWith { m.optString(it) } }.orEmpty()
            fun str(k: String) = o.optString(k).takeIf { o.has(k) && !o.isNull(k) && it.isNotBlank() }
            val type = when (o.optString("type", "form").lowercase()) {
                "form" -> Type.FORM
                "web", "webview", "browser" -> Type.WEB
                else -> fail("\"login.type\" must be \"form\" or \"web\"")
            }
            val spec = LoginSpec(
                type = type,
                url = str("url") ?: fail("\"login.url\" is missing"),
                jsonBody = o.optString("body", "form").lowercase() == "json",
                fields = map("fields"),
                prefetchUrl = o.optJSONObject("prefetch")?.let { p -> p.optString("url").takeIf { it.isNotBlank() } ?: fail("\"login.prefetch.url\" is missing") },
                prefetch = o.optJSONObject("prefetch")?.optJSONObject("fields")?.let { m -> m.keys().asSequence().associateWith { m.optString(it) } }.orEmpty(),
                token = str("token"),
                headers = map("headers"),
                cookie = str("cookie"),
                doneUrl = str("doneUrl")?.let { r -> runCatching { Regex(r) }.getOrElse { fail("\"login.doneUrl\" isn't a valid regex") } },
                error = str("error"),
                loggedOutWhen = str("loggedOutWhen"),
                optional = o.optBoolean("optional", false),
                usernameLabel = o.optString("usernameLabel", "Username"),
                passwordLabel = o.optString("passwordLabel", "Password"),
                message = o.optString("message"),
            )
            if (type == Type.FORM && spec.fields.isEmpty()) fail("\"login.fields\" is missing (e.g. {\"user\": \"{username}\", \"pass\": \"{password}\"})")
            if (type == Type.WEB && spec.doneUrl == null && spec.cookie == null) fail("a \"web\" login needs \"login.doneUrl\" or \"login.cookie\" to know when you're in")
            if (spec.headers.values.any { "{token}" in it } && spec.token == null) fail("\"login.headers\" uses {token} but \"login.token\" is missing")
            return spec
        }
    }
}

/**
 * Cookies kept across app restarts, for one extension. Session cookies are kept too: many
 * sites' login cookies have no expiry unless "remember me" is ticked.
 */
class SavedCookieJar(private val prefs: SharedPreferences, private val key: String) : CookieJar {
    private val cookies = ArrayList<Cookie>()

    init {
        val raw = prefs.getString(key, null)
        if (raw != null) runCatching {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                cookies += Cookie.Builder().name(o.getString("n")).value(o.getString("v")).path(o.optString("p", "/"))
                    .apply {
                        if (o.optBoolean("h")) hostOnlyDomain(o.getString("d")) else domain(o.getString("d"))
                        if (o.optBoolean("s")) secure()
                        if (o.optBoolean("o")) httpOnly()
                        if (o.has("e")) expiresAt(o.getLong("e"))
                    }.build()
            }
        }
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        cookies.forEach { c -> this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path } }
        this.cookies += cookies
        save()
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        if (cookies.removeAll { it.persistent && it.expiresAt < now }) save()
        return cookies.filter { it.matches(url) }
    }

    @Synchronized
    fun has(name: String) = System.currentTimeMillis().let { now -> cookies.any { it.name == name && (!it.persistent || it.expiresAt >= now) } }

    @Synchronized
    fun clear() { cookies.clear(); prefs.edit().remove(key).apply() }

    /** Adds simple name=value cookies for [url]'s host, e.g. ones copied from the login web page. */
    fun addAll(url: HttpUrl, header: String) {
        val list = header.split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            Cookie.Builder().name(part.substring(0, eq).trim()).value(part.substring(eq + 1).trim()).domain(url.host).path("/")
                .expiresAt(System.currentTimeMillis() + YEAR_MS).apply { if (url.isHttps) secure() }.build()
        }
        saveFromResponse(url, list)
    }

    private fun save() {
        val a = JSONArray()
        cookies.forEach { c ->
            a.put(JSONObject().apply {
                put("n", c.name); put("v", c.value); put("d", c.domain); put("p", c.path)
                put("h", c.hostOnly); put("s", c.secure); put("o", c.httpOnly)
                if (c.persistent) put("e", c.expiresAt)
            })
        }
        prefs.edit().putString(key, a.toString()).apply()
    }

    private companion object { const val YEAR_MS = 365L * 24 * 3600 * 1000 }
}

/** Who is logged in to which extension (on this device). */
class ExtensionLogins(context: Context) {
    private val prefs = context.getSharedPreferences("extension_logins", Context.MODE_PRIVATE)
    private val jars = HashMap<String, SavedCookieJar>()

    @Synchronized
    fun jar(id: String): SavedCookieJar = jars.getOrPut(id) { SavedCookieJar(prefs, "$id.cookies") }

    fun token(id: String): String? = prefs.getString("$id.token", null)
    fun username(id: String): String? = prefs.getString("$id.user", null)

    fun isLoggedIn(id: String, login: LoginSpec): Boolean {
        if (!prefs.getBoolean("$id.in", false)) return false
        if (login.cookie != null && !jar(id).has(login.cookie)) return false
        if (login.token != null && token(id).isNullOrEmpty()) return false
        return true
    }

    fun loggedIn(id: String, username: String, token: String?) {
        prefs.edit().putBoolean("$id.in", true).putString("$id.user", username).putString("$id.token", token).apply()
    }

    /** The site said the login has expired: ask again next time. Cookies stay (the site may refresh them). */
    fun expired(id: String) = prefs.edit().putBoolean("$id.in", false).apply()

    fun logOut(id: String) {
        prefs.edit().remove("$id.in").remove("$id.user").remove("$id.token").apply()
        jar(id).clear()
    }
}

/** Runs a "form" login: optional prefetch page, then the username and password to [LoginSpec.url]. */
object FormLogin {
    /** Returns the token (if the spec has one). Throws [ApiException] with a reason to show. */
    suspend fun run(
        http: OkHttpClient, spec: ExtensionSpec, login: LoginSpec, username: String, password: String,
    ): String? = withContext(Dispatchers.IO) {
        val base = spec.baseUrl.toHttpUrl()
        fun resolve(u: String): HttpUrl = base.resolve(u) ?: throw ApiException("Bad login address: $u")
        val loginUrl = resolve(login.url)
        if (!loginUrl.isHttps && loginUrl.host != "localhost" && loginUrl.host != "127.0.0.1") throw ApiException("${spec.name}: logins must use https")
        fun Request.Builder.siteHeaders() = apply { spec.headers.forEach { (k, v) -> header(k, v) } }
        try {
            val vars = HashMap<String, String>()
            vars["username"] = username
            vars["password"] = password
            val hidden = LinkedHashMap<String, String>()
            login.prefetchUrl?.let { pu ->
                val text = http.newCall(Request.Builder().url(resolve(pu)).siteHeaders().build()).execute().use { r ->
                    if (!r.isSuccessful) throw ApiException("${spec.name} login page: error ${r.code}", r.code)
                    r.body?.string().orEmpty()
                }
                login.prefetch.forEach { (name, expr) ->
                    val v = read(text, resolve(pu).toString(), expr) ?: throw ApiException("${spec.name}: couldn't find \"$name\" on the login page")
                    hidden[name] = v
                    vars[name] = v
                }
            }
            fun fill(t: String) = Regex("""\{([^{}]+)\}""").replace(t) { m -> vars[m.groupValues[1]] ?: m.value }
            val values = LinkedHashMap<String, String>()
            hidden.forEach { (k, v) -> values[k] = v }
            login.fields.forEach { (k, v) -> values[k] = if (v.startsWith("=")) v.substring(1) else fill(v) }
            val body = if (login.jsonBody) JSONObject(values as Map<*, *>).toString().toRequestBody("application/json".toMediaType())
            else FormBody.Builder().apply { values.forEach { (k, v) -> add(k, v) } }.build()
            val (code, text) = http.newCall(Request.Builder().url(loginUrl).post(body).siteHeaders().build()).execute().use { r ->
                r.code to r.body?.string().orEmpty()
            }
            val err = login.error?.let { read(text, loginUrl.toString(), it) }
            if (err != null) throw ApiException(err.ifBlank { "${spec.name} didn't accept that username and password" }.take(200))
            if (code == 401 || code == 403) throw ApiException("${spec.name} didn't accept that username and password", code)
            if (code !in 200..399) throw ApiException("${spec.name} login failed (error $code)", code)
            val token = login.token?.let { path ->
                val root = runCatching { JSONTokener(text).nextValue() }.getOrNull()
                JsonPaths.text(root, path)?.takeIf { it.isNotBlank() } ?: throw ApiException("${spec.name} didn't accept that username and password")
            }
            if (login.cookie != null && (http.cookieJar as? SavedCookieJar)?.has(login.cookie) == false)
                throw ApiException("${spec.name} didn't accept that username and password")
            token
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException("Couldn't reach ${spec.name} (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** [expr] in a response: a JSON path if it's JSON, else a CSS selector ("sel@attr"). */
    fun read(text: String, url: String, expr: String): String? {
        val t = text.trimStart()
        if (t.startsWith("{") || t.startsWith("[")) {
            val root = runCatching { JSONTokener(t).nextValue() }.getOrNull()
            if (root != null) return JsonPaths.text(root, expr)
        }
        val doc = Jsoup.parse(text, url)
        return HtmlFields.text(doc, expr)
    }
}
