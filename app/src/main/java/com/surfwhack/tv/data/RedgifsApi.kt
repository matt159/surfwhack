package com.surfwhack.tv.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** A failure with a message fit to show. [status] is the HTTP status when a site refused (0 otherwise). */
class ApiException(message: String, val status: Int = 0) : IOException(message)

class Page<T>(val items: List<T>, val nextPage: Int?)

/**
 * Redgifs' web API, used the same way their website uses it: an anonymous temporary token,
 * no account. The token is tied to our IP address and user agent, so it's re-requested
 * whenever Redgifs says it no longer matches (e.g. the VPN changed server).
 */
class RedgifsApi(private val http: OkHttpClient, private val baseUrl: String = BASE, private val minGapMs: Long = MIN_GAP_MS) {
    private val lock = Mutex()
    private var token: String? = null
    private var tokenTime = 0L

    // ---- staying under Redgifs' rate limit ----------------------------------------------------
    // Requests are spaced out ([minGapMs] apart, at most [MAX_CONCURRENT] at once), identical
    // requests made at the same time share one answer, recent answers are reused for a couple
    // of minutes, and when Redgifs says "too many requests" (429) every request waits (as long
    // as it asks, or 5 s, 10 s, 20 s...) and tries again instead of failing straight away.

    private val permits = Semaphore(MAX_CONCURRENT)
    private val paceLock = Mutex()
    private var lastStart = 0L
    @Volatile private var coolUntil = 0L
    private val shared = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = HashMap<String, Deferred<String>>()
    private val cache = object : LinkedHashMap<String, Pair<Long, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>?) = size > CACHE_SIZE
    }

    private suspend fun token(force: Boolean): String = lock.withLock {
        val now = System.currentTimeMillis()
        token?.takeIf { !force && now - tokenTime < 12 * 60 * 60 * 1000L }?.let { return@withLock it }
        var backoff = FIRST_BACKOFF_MS
        repeat(MAX_TRIES) { attempt ->
            waitForCooldown()
            val result: Any = withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url("$baseUrl/v2/auth/temporary").build()).execute().use { r ->
                    when {
                        r.code == 429 -> rateLimited(r, backoff)
                        !r.isSuccessful -> throw ApiException("Couldn't connect to Redgifs (${r.code}).")
                        else -> JSONObject(r.body!!.string())
                    }
                }
            }
            if (result is JSONObject) return@withLock result.getString("token").also { token = it; tokenTime = System.currentTimeMillis() }
            if (attempt < MAX_TRIES - 1) backoff *= 2
        }
        throw rateLimitError()
    }

    private suspend fun waitForCooldown() {
        while (true) {
            val wait = coolUntil - System.currentTimeMillis()
            if (wait <= 0) return
            delay(wait)
        }
    }

    /** Spaces request starts at least [minGapMs] apart. */
    private suspend fun pace() = paceLock.withLock {
        val wait = minGapMs - (System.currentTimeMillis() - lastStart)
        if (wait > 0) delay(wait)
        lastStart = System.currentTimeMillis()
    }

    /** A 429: everyone waits until Redgifs is ready again. Returns a marker for the caller to retry. */
    private fun rateLimited(r: Response, fallbackMs: Long): Any {
        val retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
        val reset = resetIn(r)
        val wait = (retryAfter ?: reset ?: fallbackMs).coerceIn(1_000, MAX_WAIT_MS)
        coolUntil = maxOf(coolUntil, System.currentTimeMillis() + wait)
        Log.w(JsonClient.TAG, "Redgifs rate limit: waiting ${wait / 1000}s")
        return RATE_LIMITED
    }

    /** From X-RateLimit-Reset (seconds from now, or a unix time), if sent. */
    private fun resetIn(r: Response): Long? {
        val v = (r.header("X-RateLimit-Reset") ?: r.header("RateLimit-Reset"))?.trim()?.toLongOrNull() ?: return null
        val now = System.currentTimeMillis()
        return if (v > 1_000_000_000L) (v * 1000 - now).takeIf { it > 0 } else v * 1000
    }

    /** If Redgifs says we're about to run out, slow down before it refuses. */
    private fun noteRemaining(r: Response) {
        val remaining = (r.header("X-RateLimit-Remaining") ?: r.header("RateLimit-Remaining"))?.trim()?.toLongOrNull() ?: return
        if (remaining <= 1) resetIn(r)?.let { coolUntil = maxOf(coolUntil, System.currentTimeMillis() + it.coerceAtMost(MAX_WAIT_MS)) }
    }

    private fun rateLimitError() = ApiException("Redgifs is limiting requests right now. Wait a minute, then press OK to try again.", 429)

    private suspend fun get(pathAndQuery: String): String {
        synchronized(cache) { cache[pathAndQuery]?.takeIf { System.currentTimeMillis() - it.first < CACHE_MS }?.let { return it.second } }
        val job = synchronized(inFlight) {
            inFlight[pathAndQuery] ?: shared.async { fetch(pathAndQuery) }.also { d ->
                inFlight[pathAndQuery] = d
                d.invokeOnCompletion { synchronized(inFlight) { if (inFlight[pathAndQuery] === d) inFlight.remove(pathAndQuery) } }
            }
        }
        return job.await()
    }

    private suspend fun fetch(pathAndQuery: String): String {
        var backoff = FIRST_BACKOFF_MS
        var newToken = false
        var forceToken = false
        var tries = 0
        while (true) {
            waitForCooldown()
            val tok = token(force = forceToken)
            forceToken = false
            val result: Any = permits.withPermit {
                pace()
                withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(baseUrl + pathAndQuery).header("Authorization", "Bearer $tok").build()
                    http.newCall(req).execute().use { r ->
                        when {
                            r.code == 401 && !newToken -> UNAUTHORIZED // token expired / IP changed: get a new one
                            r.code == 401 -> throw ApiException("Redgifs login failed.")
                            r.code == 429 -> rateLimited(r, backoff)
                            r.code == 404 -> throw ApiException("Not found.")
                            r.code == 403 || r.code == 451 -> throw ApiException(
                                "Redgifs refused access (${r.code}). It may be blocked where your VPN server is — try a different US state."
                            )
                            !r.isSuccessful -> throw ApiException("Redgifs error ${r.code}")
                            else -> { noteRemaining(r); r.body!!.string() }
                        }
                    }
                }
            }
            when (result) {
                is String -> {
                    synchronized(cache) { cache[pathAndQuery] = System.currentTimeMillis() to result }
                    return result
                }
                UNAUTHORIZED -> { newToken = true; forceToken = true }
                else -> {
                    if (++tries >= MAX_TRIES) throw rateLimitError()
                    backoff *= 2
                }
            }
        }
    }

    private suspend fun getObject(pathAndQuery: String) = get(pathAndQuery).let { JSONObject(it) }

    private suspend fun gifPage(pathAndQuery: String, page: Int, hasPages: Boolean = true): Page<MediaItem> {
        val json = getObject(pathAndQuery)
        return withContext(Dispatchers.Default) {
            val arr = json.optJSONArray("gifs") ?: JSONArray()
            val out = ArrayList<MediaItem>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { MediaItem.fromRedgifs(it) }?.let(out::add)
            }
            val pages = json.optInt("pages", 1)
            Page(out, if (hasPages && page < pages && out.isNotEmpty()) page + 1 else null)
        }
    }

    private fun typeParam(type: String?) = if (type != null) "&type=$type" else ""

    // ---- media feeds -------------------------------------------------------------------------

    /** One clip by id (e.g. from a Reddit link). */
    suspend fun gif(id: String): MediaItem? =
        getObject("/v2/gifs/${enc(id.lowercase())}").optJSONObject("gif")?.let { MediaItem.fromRedgifs(it) }

    /** Redgifs' front-page trending feed: one page of ~100 videos. */
    suspend fun trending(): Page<MediaItem> = gifPage("/v2/feeds/trending/popular", 1, hasPages = false)

    /** All of Redgifs, or a text search. [type] is "g" (videos) or "i" (images). */
    suspend fun search(text: String?, sort: SortMode, type: String?, page: Int, count: Int): Page<MediaItem> {
        val order = when (sort) {
            SortMode.HOT, SortMode.TOP_WEEK -> "top7"
            SortMode.TOP_MONTH -> "top28"
            SortMode.TOP_ALL -> "top"
            SortMode.NEW -> "latest"
        }
        val q = if (text.isNullOrBlank()) "" else "search_text=${enc(text)}&"
        return gifPage("/v2/gifs/search?${q}order=$order&count=$count&page=$page${typeParam(type)}", page)
    }

    suspend fun niche(id: String, sort: SortMode, type: String?, page: Int, count: Int): Page<MediaItem> {
        val order = when (sort) {
            SortMode.HOT -> "hot"
            SortMode.NEW -> "latest"
            else -> "best"
        }
        return gifPage("/v2/niches/${enc(id)}/gifs?order=$order&count=$count&page=$page${typeParam(type)}", page)
    }

    suspend fun creator(username: String, sort: SortMode, type: String?, page: Int, count: Int): Page<MediaItem> {
        val order = when (sort) {
            SortMode.HOT -> "trending"
            SortMode.TOP_WEEK -> "top7"
            SortMode.TOP_MONTH -> "top28"
            SortMode.TOP_ALL -> "top"
            SortMode.NEW -> "latest"
        }
        return gifPage("/v2/users/${enc(username)}/search?order=$order&count=$count&page=$page${typeParam(type)}", page)
    }

    // ---- browsing niches & creators -------------------------------------------------------------

    suspend fun trendingNiches(): List<Followable> = parseNiches(getObject("/v2/niches/trending")).items

    /** All niches, most popular first. */
    suspend fun niches(page: Int): Page<Followable> = parseNiches(getObject("/v2/niches?count=100&page=$page"))

    suspend fun searchNiches(query: String, page: Int): Page<Followable> =
        parseNiches(getObject("/v2/search/niches?query=${enc(query)}&page=$page"))

    /** A niche's name, cover picture and description. */
    class NicheInfo(val id: String, val name: String, val cover: String, val description: String)

    suspend fun nicheInfo(id: String): NicheInfo {
        val n = getObject("/v2/niches/${enc(id)}").optJSONObject("niche") ?: JSONObject()
        return NicheInfo(id, n.optString("name", nicheName(id)), n.optString("cover").takeIf { it != "null" }.orEmpty(),
            n.optString("description").takeIf { it != "null" }.orEmpty())
    }

    /** The niche's most popular creators. */
    suspend fun nicheTopCreators(id: String): List<Followable> = parseCreators(getObject("/v2/niches/${enc(id)}/top-creators"), "creators").items

    suspend fun relatedNiches(id: String): List<Followable> = parseNiches(getObject("/v2/niches/${enc(id)}/related")).items

    suspend fun searchCreators(query: String, page: Int): Page<Followable> =
        parseCreators(getObject("/v2/search/creators?query=${enc(query)}&page=$page"), "items")

    private suspend fun parseCreators(json: JSONObject, key: String): Page<Followable> {
        return withContext(Dispatchers.Default) {
            val arr = json.optJSONArray(key) ?: JSONArray()
            val out = ArrayList<Followable>()
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i) ?: continue
                val username = u.optString("username")
                if (username.isEmpty()) continue
                val gifs = u.optInt("publishedGifs", u.optInt("gifs"))
                val display = u.optString("name").trim().takeIf { it.isNotEmpty() && it != "null" && !it.equals(username, true) }
                val meta = buildString {
                    if (display != null) append(display).append("  ·  ")
                    append("${compact(gifs.toLong())} posts  ·  ${compact(u.optLong("followers"))} followers")
                    if (u.optBoolean("verified")) append("  ·  ✔")
                }
                out.add(Followable(Followable.Type.CREATOR, username, username, meta, image = u.optString("profileImageUrl").takeIf { it != "null" }.orEmpty()))
            }
            Page(out, pageAfter(json, out.size))
        }
    }

    private suspend fun parseNiches(json: JSONObject) = withContext(Dispatchers.Default) {
        val arr = json.optJSONArray("niches") ?: JSONArray()
        val out = ArrayList<Followable>()
        for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i) ?: continue
            val id = n.optString("id")
            if (id.isEmpty()) continue
            val meta = "${compact(n.optLong("gifs"))} posts  ·  ${compact(n.optLong("subscribers"))} subscribers"
            out.add(Followable(Followable.Type.NICHE, id, n.optString("name", id), meta, image = n.optString("thumbnail").takeIf { it != "null" }.orEmpty()))
        }
        Page(out, pageAfter(json, out.size))
    }

    private fun pageAfter(json: JSONObject, got: Int): Int? {
        val page = json.optInt("page", 1)
        return if (got > 0 && page < json.optInt("pages", 1)) page + 1 else null
    }


    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        const val BASE = "https://api.redgifs.com"
        /** Request starts at least this far apart. */
        const val MIN_GAP_MS = 250L
        private const val MAX_CONCURRENT = 3
        /** Answers reused for this long (same feed page, niche info...). */
        private const val CACHE_MS = 2 * 60_000L
        private const val CACHE_SIZE = 150
        /** Attempts when rate-limited, waiting 5 s, 10 s, 20 s (or as Redgifs asks) in between. */
        private const val MAX_TRIES = 4
        private const val FIRST_BACKOFF_MS = 5_000L
        private const val MAX_WAIT_MS = 60_000L
        private val RATE_LIMITED = Any()
        private val UNAUTHORIZED = Any()
    }
}

/** 1234567 → "1.2M". */
fun compact(n: Long): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000f)
    n >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", n / 1_000f)
    else -> n.toString()
}
