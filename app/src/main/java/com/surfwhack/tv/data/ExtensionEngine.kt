package com.surfwhack.tv.data

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min

/*
 * The parts of the extension engine that don't depend on a particular file: expressions over
 * HTML and JSON, templates with filters, the HTTP layer (pacing per host, retries, robots.txt),
 * page rendering, and headers for playing media. See extensions/README.md for the syntax.
 */

// ---- expressions ---------------------------------------------------------------------------

/**
 * Expressions read values from a node: a Jsoup [Element] (HTML) or a JSON value.
 *
 * - HTML: "h2" (text), "a@href" (attribute; links made absolute), "@data-id" (the node's own
 *   attribute), "." (the node's own text). Script and style elements give their source.
 * - JSON: dot paths, "data.0.title"; "$" is the node itself.
 * - Either, then "@json:path": parse the text as JSON and walk the path
 *   ("script#__NEXT_DATA__@json:props.pageProps.files").
 * - Either, then "@js:name" or "@js:name.path": find `name: <JSON>` or `name = <JSON>` in the
 *   text (inline scripts) and read it.
 * - In HTML, "@json:" and "@js:" try every element the selector matches ("script@js:flashvars"
 *   finds flashvars in whichever script has it).
 */
object Exprs {
    private val URL_ATTRS = setOf("href", "src", "data-src", "poster", "srcset", "content", "data-href", "data-url", "action", "data-video", "data-file")

    /** One value as text, or null if missing. */
    fun text(node: Any?, expr: String): String? = toText(value(node, expr))

    /** A list of nodes (for "items" and "each"): elements, or the entries of a JSON array. */
    fun list(node: Any?, expr: String): List<Any?> {
        val (base, tail) = splitTail(expr)
        if (tail == null && node is Element) return node.select(base.ifEmpty { "*" }).toList()
        return when (val v = value(node, expr)) {
            null -> emptyList()
            is JSONArray -> (0 until v.length()).map { v.opt(it) }
            else -> listOf(v)
        }
    }

    /**
     * Every text [expr] gives, in page order: for a plain HTML expression one per matching
     * element ("script@html" → each script), otherwise just [text]. Regex fields try them all.
     */
    fun texts(node: Any?, expr: String): Sequence<String> {
        val (base, tail) = splitTail(expr)
        if (tail == null && node is Element) return htmlTexts(node, base)
        return listOfNotNull(text(node, expr)).asSequence()
    }

    /** One value: a String, number, Boolean, JSONObject, JSONArray or Element; null if missing. */
    fun value(node: Any?, expr: String): Any? {
        val (base, tail) = splitTail(expr)
        if (tail == null) return when (node) {
            is Element -> htmlText(node, base)
            else -> JsonPaths.get(node, base)
        }
        // Text of the base, then JSON inside it. In HTML every element the selector matches is
        // tried in turn (e.g. each <script> until one assigns the name), first hit wins.
        if (node is Element) return htmlTexts(node, base).firstNotNullOfOrNull { inner(it, tail) }
        return inner(toText(JsonPaths.get(node, base)) ?: return null, tail)
    }

    private fun inner(raw: String, tail: String): Any? {
        return when {
            tail.startsWith("json:") -> {
                val parsed = parseJson(raw) ?: return null
                JsonPaths.get(parsed, tail.removePrefix("json:"))
            }
            tail.startsWith("js:") -> {
                val spec = tail.removePrefix("js:")
                val name = spec.substringBefore('.')
                val found = JsLiteral.find(raw, name) ?: return null
                if ('.' in spec) JsonPaths.get(found, spec.substringAfter('.')) else found
            }
            else -> null
        }
    }

    /** Splits "base@json:path" / "base@js:name" into (base, "json:path"). */
    private fun splitTail(expr: String): Pair<String, String?> {
        val e = expr.trim()
        for (marker in listOf("@json:", "@js:")) {
            val i = e.indexOf(marker)
            if (i >= 0) return e.substring(0, i).trim() to e.substring(i + 1)
        }
        if (e.endsWith("@json")) return e.removeSuffix("@json").trim() to "json:"
        return e to null
    }

    private fun selAttr(expr: String): Pair<String, String?> {
        val at = expr.lastIndexOf('@')
        return if (at >= 0 && !expr.substring(at + 1).contains(' ')) expr.substring(0, at).trim() to expr.substring(at + 1) else expr.trim() to null
    }

    /** The text of every element [expr] matches (at most 200), in page order. */
    private fun htmlTexts(el: Element, expr: String): Sequence<String> {
        val (sel, attr) = selAttr(expr)
        val targets = if (sel.isEmpty() || sel == "." || sel == "$") listOf(el) else el.select(sel).take(200)
        return targets.asSequence().mapNotNull { textOf(it, attr) }
    }

    private fun htmlText(el: Element, expr: String): String? {
        val (sel, attr) = selAttr(expr)
        val target = if (sel.isEmpty() || sel == "." || sel == "$") el else el.selectFirst(sel) ?: return null
        return textOf(target, attr)
    }

    private fun textOf(target: Element, attr: String?): String? {
        return when {
            attr == null -> if (target.tagName() == "script" || target.tagName() == "style") target.data().trim() else target.text().trim()
            attr == "html" -> target.html()
            attr in URL_ATTRS -> target.absUrl(attr).ifEmpty { target.attr(attr) }.takeIf { it.isNotEmpty() }
            else -> target.attr(attr).takeIf { target.hasAttr(attr) }
        }
    }

    fun toText(v: Any?): String? = when (v) {
        null, JSONObject.NULL -> null
        is Element -> v.text()
        is Double -> if (v % 1.0 == 0.0 && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
        else -> v.toString()
    }

    fun parseJson(text: String): Any? = runCatching { JSONTokener(text.trim()).nextValue() }.getOrNull()
        ?.takeIf { it is JSONObject || it is JSONArray }
}

/** Finds a JSON-ish literal assigned to [name] inside JavaScript: `name: [...]`, `"name": {...}`, `var name = "...";`. */
object JsLiteral {
    fun find(source: String, name: String): Any? {
        val re = Regex("""(?:["']${Regex.escape(name)}["']|\b${Regex.escape(name)}\b)\s*[:=]\s*""")
        for (m in re.findAll(source)) {
            val start = m.range.last + 1
            if (start >= source.length) continue
            // org.json is lenient: single quotes and unquoted keys are fine.
            val v = runCatching { JSONTokener(source.substring(start)).nextValue() }.getOrNull() ?: continue
            if (v is String && source[start] != '"' && source[start] != '\'') continue // a bare word, e.g. a variable
            return v
        }
        return null
    }
}

// ---- templates -----------------------------------------------------------------------------

/**
 * "{name|filter|filter:arg}" placeholders. [resolve] gives a name's value (null = missing).
 * Filters: url, raw (URLs only: don't encode), urldecode, lower, upper, trim, base64,
 * base64url, unbase64, md5, sha1, sha256, hex, hmac_sha1:KEY, hmac_sha256:KEY, replace:A:B,
 * add:N, sub:N, mul:N, div:N, mod:N, int, json (quoted JSON string), default:TEXT.
 * KEY and N may be literals or $field / variable names.
 */
object Templates {
    private val PLACEHOLDER = Regex("""\{([^{}]+)\}""")

    fun has(t: String) = PLACEHOLDER.containsMatchIn(t)

    /**
     * Fills [template]. Returns null if a placeholder is missing, unless [keepMissing] (then it's
     * left as written). [encode] URL-encodes each value (unless it uses the "raw" filter).
     */
    fun fill(template: String, resolve: (String) -> String?, encode: Boolean = false, keepMissing: Boolean = false): String? {
        var missing = false
        val out = PLACEHOLDER.replace(template) { m ->
            val v = one(m.groupValues[1], resolve, encode)
            if (v == null) { if (!keepMissing) missing = true; m.value } else v
        }
        return if (missing) null else out
    }

    /** A whole-value template "{x|int}" in a JSON body becomes a number (or true/false). */
    fun typed(template: String, resolve: (String) -> String?): Any? {
        val m = PLACEHOLDER.matchEntire(template.trim())
        if (m != null) {
            val parts = m.groupValues[1].split('|').map { it.trim() }
            val v = one(m.groupValues[1], resolve, false) ?: return null
            when (parts.lastOrNull()) {
                "int", "number" -> return v.toLongOrNull() ?: v.toDoubleOrNull() ?: v
                "bool" -> return v.equals("true", true) || v == "1"
                "jsonvalue" -> return Exprs.parseJson(v) ?: v
            }
            return v
        }
        return fill(template, resolve)
    }

    private fun one(inner: String, resolve: (String) -> String?, encode: Boolean): String? {
        val parts = splitFilters(inner)
        val name = parts[0]
        var v: String? = resolve(name)
        var raw = false
        for (f in parts.drop(1)) {
            val fname = f.substringBefore(':')
            val args = if (':' in f) f.substringAfter(':') else ""
            if (fname == "default") { if (v.isNullOrEmpty()) v = args; continue }
            if (fname == "raw") { raw = true; continue }
            val cur = v ?: continue
            v = apply(fname, args, cur, resolve)
        }
        val out = v ?: return null
        return if (encode && !raw) URLEncoder.encode(out, "UTF-8").replace("+", "%20") else out
    }

    private fun splitFilters(s: String): List<String> = s.split('|').map { it.trim() }

    /** A filter argument: a number or literal, or a $field / variable name. */
    private fun arg(a: String, resolve: (String) -> String?): String = if (num(a) != null) a else resolve(a) ?: a

    private fun num(s: String) = s.trim().toDoubleOrNull()

    private fun fmt(d: Double) = if (d % 1.0 == 0.0 && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()

    private fun apply(f: String, args: String, v: String, resolve: (String) -> String?): String? = when (f) {
        "url" -> URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        "urldecode" -> runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
        "lower" -> v.lowercase()
        "upper" -> v.uppercase()
        "trim" -> v.trim()
        "base64" -> Base64.encodeToString(v.toByteArray(), Base64.NO_WRAP)
        "base64url" -> Base64.encodeToString(v.toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        "unbase64" -> runCatching { String(Base64.decode(v, Base64.DEFAULT or Base64.URL_SAFE)) }.getOrNull()
            ?: runCatching { String(Base64.decode(v, Base64.DEFAULT)) }.getOrNull()
        "md5" -> hash("MD5", v)
        "sha1" -> hash("SHA-1", v)
        "sha256" -> hash("SHA-256", v)
        "hex" -> v.toByteArray().joinToString("") { "%02x".format(it) }
        "hmac_sha1" -> hmac("HmacSHA1", arg(args, resolve), v)
        "hmac_sha256" -> hmac("HmacSHA256", arg(args, resolve), v)
        "replace" -> { val a = args.substringBefore(':'); val b = args.substringAfter(':', ""); v.replace(a, b) }
        "add", "sub", "mul", "div", "mod" -> {
            val x = num(v); val y = num(arg(args, resolve))
            if (x == null || y == null || (y == 0.0 && (f == "div" || f == "mod"))) null else fmt(when (f) {
                "add" -> x + y; "sub" -> x - y; "mul" -> x * y
                "div" -> x / y
                else -> x % y
            })
        }
        "int" -> num(v)?.toLong()?.toString()
        "number", "bool", "jsonvalue" -> v
        "json" -> JSONObject.quote(v)
        else -> v
    }

    private fun hash(alg: String, v: String) = MessageDigest.getInstance(alg).digest(v.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hmac(alg: String, key: String, v: String): String {
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key.toByteArray(), alg))
        return mac.doFinal(v.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

// ---- HTTP ------------------------------------------------------------------------------------

/** What the extension engine needs from a response. */
class FetchedPage(val url: HttpUrl, val status: Int, val headers: Headers, val contentType: String, val text: String) {
    /** {response.url}, {response.status}, {response.header.Name} for templates. */
    fun vars(): Map<String, String> = buildMap {
        put("response.url", url.toString())
        put("pageUrl", url.toString())
        put("response.status", status.toString())
        headers.names().forEach { put("response.header.${it.lowercase()}", headers[it].orEmpty()) }
    }
}

/** How a page is rendered in a browser view before reading it ("render" in an extension file). */
class RenderSpec(
    /** Wait until this CSS selector matches (default: page finished loading). */
    val waitFor: String?,
    /** Then click this (e.g. "button.get-link", "Load more")... */
    val click: String?,
    /** ...this many times. */
    val clicks: Int,
    /** After clicking, wait for this selector. */
    val then: String?,
    val timeoutMs: Long,
)

/** Loads a page in a real browser view (JavaScript runs) and returns its HTML. */
interface PageRenderer {
    /** Returns the final URL and the page's HTML. */
    suspend fun render(url: String, headers: Map<String, String>, cookies: String?, spec: RenderSpec): Pair<String, String>
}

/**
 * Requests for one extension: pacing per host (at least [minIntervalMs] apart, or the host's
 * Crawl-delay), robots.txt (if [obeyRobots]), redirects checked hop by hop, retries with
 * backoff on 429/503 and network errors, size cap, readable errors.
 */
class ExtensionHttp(
    http: OkHttpClient,
    private val siteName: String,
    private val minIntervalMs: Long,
    private val obeyRobots: Boolean,
    private val renderer: PageRenderer? = null,
    private val maxBytes: Int = 8 * 1024 * 1024,
    private val retries: Int = 2,
) {
    private val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val robots = RobotsGate(http, siteName)
    private val hostLocks = HashMap<String, Mutex>()
    private val lastAt = HashMap<String, Long>()

    private fun lockFor(host: String) = synchronized(hostLocks) { hostLocks.getOrPut(host) { Mutex() } }

    private suspend fun crawlDelayMs(url: HttpUrl): Long {
        if (!obeyRobots) return 0
        val rules = robots.check(url)
        return ((rules.crawlDelaySeconds ?: 0.0) * 1000).toLong()
    }

    private suspend fun pace(url: HttpUrl, extraMs: Long) {
        val gap = max(minIntervalMs, extraMs)
        val last = synchronized(lastAt) { lastAt[url.host] ?: 0L }
        val wait = gap - (System.currentTimeMillis() - last)
        if (wait > 0) delay(wait)
    }

    private fun mark(url: HttpUrl) = synchronized(lastAt) { lastAt[url.host] = System.currentTimeMillis() }

    suspend fun send(start: HttpUrl, method: String = "GET", body: RequestBody? = null, headers: Map<String, String> = emptyMap()): FetchedPage {
        var url = start
        var m = method
        var b = body
        repeat(MAX_REDIRECTS + 1) {
            val r = lockFor(url.host).withLock {
                val delayMs = crawlDelayMs(url) // also refuses pages robots.txt disallows
                attempt(url, m, b, headers, delayMs)
            }
            if (r is Hop.Done) return r.page
            r as Hop.Redirect
            // 303 (and 301/302 after a POST, like browsers) become GETs.
            if (r.code == 303 || ((r.code == 301 || r.code == 302) && m != "GET")) { m = "GET"; b = null }
            url = r.to
        }
        throw ApiException("$siteName redirected too many times")
    }

    private sealed class Hop {
        class Done(val page: FetchedPage) : Hop()
        class Redirect(val to: HttpUrl, val code: Int) : Hop()
    }

    private suspend fun attempt(url: HttpUrl, method: String, body: RequestBody?, headers: Map<String, String>, delayMs: Long): Hop {
        var tries = 0
        while (true) {
            pace(url, delayMs)
            val result: Any = try {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(url).method(method, if (method == "GET" || method == "HEAD") null else body ?: ByteArray(0).toRequestBody(null))
                        .apply { headers.forEach { (k, v) -> header(k, v) } }.build()
                    client.newCall(req).execute().use { r -> read(url, r) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                throw e
            } catch (e: Exception) {
                e
            } finally {
                mark(url)
            }
            when (result) {
                is Hop -> return result
                is Retry -> {
                    if (tries++ >= retries) throw result.error
                    delay(result.waitMs ?: (2_000L shl (tries - 1)))
                }
                is Exception -> {
                    if (tries++ >= retries) {
                        Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: ${result.javaClass.simpleName}: ${result.message}")
                        throw ApiException("Couldn't reach $siteName (${result.message ?: result.javaClass.simpleName})")
                    }
                    delay(2_000L shl (tries - 1))
                }
            }
        }
    }

    private class Retry(val error: ApiException, val waitMs: Long?)

    private fun read(url: HttpUrl, r: Response): Any {
        if (r.isRedirect) {
            val to = r.header("Location")?.let { url.resolve(it) } ?: throw ApiException("$siteName sent a broken redirect")
            return Hop.Redirect(to, r.code)
        }
        if (r.code == 429 || r.code == 503) {
            val wait = r.header("Retry-After")?.trim()?.toLongOrNull()?.let { min(it, 30) * 1000 }
            return Retry(ApiException(
                if (r.code == 429) "$siteName says too many requests. Try again later." else "$siteName is busy (503). Try again later.", r.code), wait)
        }
        if (!r.isSuccessful) {
            Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: HTTP ${r.code}")
            throw ApiException(
                when (r.code) {
                    401, 403 -> "$siteName refused access (${r.code}). It may need a login, or block this network."
                    404, 410 -> "That isn't on $siteName (any more)."
                    in 500..599 -> "$siteName is having problems (${r.code}). Try again later."
                    else -> "$siteName error ${r.code}"
                },
                r.code,
            )
        }
        val body = r.body ?: return Hop.Done(FetchedPage(url, r.code, r.headers, "", ""))
        if (body.contentLength() > maxBytes) throw ApiException("$siteName page is too large")
        val source = body.source()
        if (source.request(maxBytes.toLong() + 1)) throw ApiException("$siteName page is too large")
        val charset = body.contentType()?.charset() ?: Charsets.UTF_8
        val text = source.buffer.readString(charset)
        return Hop.Done(FetchedPage(url, r.code, r.headers, r.header("Content-Type").orEmpty().lowercase(), text))
    }

    /** Renders [url] in a browser view (paced, robots.txt checked). */
    suspend fun render(url: HttpUrl, headers: Map<String, String>, cookies: String?, spec: RenderSpec): FetchedPage {
        val r = renderer ?: throw ApiException("$siteName needs page rendering, which isn't available here")
        return lockFor(url.host).withLock {
            val delayMs = crawlDelayMs(url)
            pace(url, delayMs)
            try {
                val (finalUrl, html) = r.render(url.toString(), headers, cookies, spec)
                FetchedPage(finalUrl.toHttpUrlOrNull() ?: url, 200, Headers.headersOf(), "text/html", html)
            } finally {
                mark(url)
            }
        }
    }

    private companion object { const val MAX_REDIRECTS = 5 }
}

// ---- headers for playing media ---------------------------------------------------------------

/**
 * Headers some media hosts need (e.g. Referer for hotlink protection), by media URL. Added to
 * requests from the player and image loader by [interceptor].
 */
object MediaHeaders {
    private const val MAX = 5000
    private val byUrl = object : LinkedHashMap<String, Map<String, String>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > MAX
    }

    fun register(urls: Collection<String>, headers: Map<String, String>) {
        if (headers.isEmpty()) return
        synchronized(byUrl) { urls.forEach { if (it.isNotEmpty()) byUrl[it] = headers } }
    }

    fun forUrl(url: String): Map<String, String>? = synchronized(byUrl) { byUrl[url] }

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val extra = forUrl(req.url.toString())
        if (extra == null) chain.proceed(req)
        else chain.proceed(req.newBuilder().apply { extra.forEach { (k, v) -> if (req.header(k) == null) header(k, v) } }.build())
    }
}
