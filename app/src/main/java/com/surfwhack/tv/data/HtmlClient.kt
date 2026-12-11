package com.surfwhack.tv.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.math.max

/** A link found on a page: absolute [url] and its visible [text]. */
data class HtmlLink(val url: String, val text: String)

/**
 * Web pages from one site, for an [ExternalProvider] whose site publishes what it needs as
 * HTML and allows automated access. The HTML counterpart of [JsonClient]:
 *
 * - **robots.txt is always obeyed.** Before any page it reads the site's robots.txt (cached
 *   for a day) and refuses pages it disallows for us or for "*". If robots.txt can't be read
 *   because of a server error, nothing is fetched until it can.
 * - **Polite pacing.** One request at a time, at least [minIntervalMs] apart, or the site's
 *   Crawl-delay if that's longer. robots.txt requests count too.
 * - **Stays on the site.** Only [baseUrl]'s host and [extraHosts] are fetched (redirects
 *   included), so a stray link can't send it elsewhere.
 * - Readable errors (as [ApiException]) and warnings in the log under [JsonClient.TAG].
 *
 * Pages are parsed with Jsoup; [links] and [nextPageUrl] help read them, and [page] turns a
 * paginated listing into [CursorPage]s whose cursor is the next page's URL.
 */
class HtmlClient(
    private val http: OkHttpClient,
    baseUrl: String,
    private val siteName: String,
    private val minIntervalMs: Long = 2_000,
    private val extraHosts: Set<String> = emptySet(),
    private val maxPageBytes: Int = 5 * 1024 * 1024,
) {
    private val base: HttpUrl = baseUrl.toHttpUrl()
    /** Redirects are followed by hand, so each hop is checked against hosts and robots.txt. */
    private val client: OkHttpClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val gate = Mutex()
    private var lastRequestAt = 0L
    private val robotsCache = HashMap<String, Pair<Long, RobotsTxt>>()

    /** [pathOrUrl] (relative to the site, or absolute) with [params], if it's on an allowed host. */
    fun resolve(pathOrUrl: String, params: Map<String, String?> = emptyMap()): HttpUrl {
        val url = base.resolve(pathOrUrl) ?: throw ApiException("Bad address for $siteName: $pathOrUrl")
        if (!isAllowedHost(url)) throw ApiException("$siteName: ${url.host} isn't part of this site")
        return url.newBuilder().apply { params.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) } }.build()
    }

    private fun isAllowedHost(url: HttpUrl) =
        (url.scheme == "https" || url.scheme == "http") && (url.host == base.host || url.host in extraHosts)

    /** Downloads and parses a page. Throws [ApiException] if robots.txt forbids it or it fails. */
    suspend fun document(pathOrUrl: String, params: Map<String, String?> = emptyMap()): Document {
        var url = resolve(pathOrUrl, params)
        return gate.withLock {
            repeat(MAX_REDIRECTS + 1) {
                val robots = robotsFor(url)
                val pathAndQuery = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
                if (!robots.isAllowed(pathAndQuery)) {
                    Log.w(JsonClient.TAG, "$siteName: robots.txt disallows $pathAndQuery")
                    throw ApiException("$siteName doesn't allow apps to read that page (robots.txt).")
                }
                pace(robots)
                when (val r = fetchPage(url)) {
                    is Fetched.Page -> return@withLock r.doc
                    is Fetched.Redirect -> url = r.to
                }
            }
            throw ApiException("$siteName redirected too many times")
        }
    }

    private sealed class Fetched {
        class Page(val doc: Document) : Fetched()
        class Redirect(val to: HttpUrl) : Fetched()
    }

    /** Links in [root] matching [cssQuery], made absolute, without duplicates or non-web links. */
    fun links(root: Element, cssQuery: String = "a[href]", sameSiteOnly: Boolean = false): List<HtmlLink> {
        val seen = HashSet<String>()
        return root.select(cssQuery).mapNotNull { a ->
            val href = a.absUrl("href").ifEmpty { return@mapNotNull null }
            val u = href.toHttpUrlOrNull() ?: return@mapNotNull null // drops mailto:, javascript: ...
            if (sameSiteOnly && !isAllowedHost(u)) return@mapNotNull null
            val clean = u.newBuilder().fragment(null).build().toString()
            if (!seen.add(clean)) null else HtmlLink(clean, a.text().trim())
        }
    }

    /**
     * The page after [doc], if any: [cssQuery] if given, otherwise rel="next" links, then a
     * link whose text is "Next", "›", "»" and the like. Only on-site URLs are returned.
     */
    fun nextPageUrl(doc: Document, cssQuery: String? = null): String? {
        val here = doc.location()
        fun ok(href: String): String? = href.toHttpUrlOrNull()
            ?.takeIf { isAllowedHost(it) }?.newBuilder()?.fragment(null)?.build()?.toString()?.takeIf { it != here }
        val candidates = sequence {
            if (cssQuery != null) yieldAll(doc.select(cssQuery))
            yieldAll(doc.select("link[rel~=(?i)\\bnext\\b], a[rel~=(?i)\\bnext\\b]"))
            yieldAll(doc.select("a[href]").filter { it.text().trim().lowercase() in NEXT_TEXTS })
        }
        return candidates.firstNotNullOfOrNull { e -> e.absUrl("href").takeIf { it.isNotEmpty() }?.let(::ok) }
    }

    /**
     * One page of a paginated listing for an [ExternalProvider]: loads [cursor] (a next-page
     * URL from an earlier call) or [firstPage], parses it with [parse], and finds the next page.
     */
    suspend fun <T> page(
        cursor: String?,
        firstPage: String,
        nextSelector: String? = null,
        parse: (Document) -> List<T>,
    ): CursorPage<T> {
        val doc = document(cursor ?: firstPage)
        val items = withContext(Dispatchers.Default) { parse(doc) }
        return CursorPage(items, nextPageUrl(doc, nextSelector))
    }

    // ---- internals --------------------------------------------------------------------------

    private suspend fun pace(robots: RobotsTxt) {
        val gap = max(minIntervalMs, ((robots.crawlDelaySeconds ?: 0.0) * 1000).toLong())
        val wait = gap - (System.currentTimeMillis() - lastRequestAt)
        if (wait > 0) delay(wait)
    }

    /** Called with [gate] held. */
    private suspend fun robotsFor(url: HttpUrl): RobotsTxt {
        val origin = "${url.scheme}://${url.host}:${url.port}"
        robotsCache[origin]?.takeIf { System.currentTimeMillis() < it.first }?.let { return it.second }
        pace(RobotsTxt.ALLOW_ALL)
        val robotsUrl = url.newBuilder().encodedPath("/robots.txt").query(null).fragment(null).build()
        val (rules, keepMs) = try {
            withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url(robotsUrl).build()).execute().use { r -> // (redirects followed for robots.txt)
                    when {
                        r.isSuccessful -> RobotsTxt.parse(readCapped(r, 512 * 1024).toString(Charsets.UTF_8), ROBOTS_AGENT) to DAY_MS
                        // No robots.txt (or not for us to see): no restrictions.
                        r.code in 400..499 -> RobotsTxt.ALLOW_ALL to DAY_MS
                        else -> {
                            Log.w(JsonClient.TAG, "$siteName robots.txt: HTTP ${r.code}; not fetching until it can be read")
                            RobotsTxt.DISALLOW_ALL to RETRY_MS
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(JsonClient.TAG, "$siteName robots.txt unreachable: ${e.message}")
            RobotsTxt.DISALLOW_ALL to RETRY_MS
        } finally {
            lastRequestAt = System.currentTimeMillis()
        }
        robotsCache[origin] = (System.currentTimeMillis() + keepMs) to rules
        return rules
    }

    /** Called with [gate] held. */
    private suspend fun fetchPage(url: HttpUrl): Fetched = try {
        withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url).header("Accept", "text/html,application/xhtml+xml").build()).execute().use { r ->
                if (r.isRedirect) {
                    val to = r.header("Location")?.let { url.resolve(it) }
                        ?: throw ApiException("$siteName sent a broken redirect")
                    if (!isAllowedHost(to)) {
                        Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: redirect off-site to ${to.host}, not followed")
                        throw ApiException("$siteName sent the app to another website (${to.host}); not followed.")
                    }
                    return@use Fetched.Redirect(to)
                }
                if (!r.isSuccessful) {
                    Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: HTTP ${r.code}")
                    throw ApiException(
                        when (r.code) {
                            401, 403 -> "$siteName refused access (${r.code}). It may block this network or VPN server, or need a login."
                            404, 410 -> "That page isn't on $siteName (any more)."
                            429 -> "$siteName says too many requests" +
                                (r.header("Retry-After")?.let { " (try again in ${it}s)" } ?: "") + ". Press OK to retry later."
                            in 500..599 -> "$siteName is having problems (${r.code}). Try again later."
                            else -> "$siteName error ${r.code}"
                        }
                    )
                }
                val type = r.header("Content-Type").orEmpty().lowercase()
                if (type.isNotEmpty() && "html" !in type) {
                    Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: not a web page ($type)")
                    throw ApiException("$siteName sent ${type.substringBefore(';')}, not a web page")
                }
                val bytes = readCapped(r, maxPageBytes)
                val charset = r.body?.contentType()?.charset()?.name()
                Fetched.Page(Jsoup.parse(bytes.inputStream(), charset, url.toString()))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException) {
        throw e
    } catch (e: Exception) {
        Log.w(JsonClient.TAG, "$siteName ${url.encodedPath}: ${e.javaClass.simpleName}: ${e.message}")
        throw ApiException("Couldn't reach $siteName (${e.message ?: e.javaClass.simpleName})")
    } finally {
        lastRequestAt = System.currentTimeMillis()
    }

    private fun readCapped(r: Response, limit: Int): ByteArray {
        val body = r.body ?: return ByteArray(0)
        if (body.contentLength() > limit) throw ApiException("$siteName page is too large")
        val source = body.source()
        if (source.request(limit.toLong() + 1)) throw ApiException("$siteName page is too large")
        return source.buffer.readByteArray()
    }

    companion object {
        /** The name robots.txt rules can address this app by ("User-agent: SurfWhack"). */
        const val ROBOTS_AGENT = "surfwhack"
        private const val DAY_MS = 24 * 3_600_000L
        private const val RETRY_MS = 10 * 60_000L
        private const val MAX_REDIRECTS = 5
        private val NEXT_TEXTS = setOf("next", "next page", "next ›", "next »", "next >", "›", "»", "older posts", "older")
    }
}
