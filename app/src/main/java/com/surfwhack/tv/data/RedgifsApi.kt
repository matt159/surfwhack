package com.surfwhack.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
class RedgifsApi(private val http: OkHttpClient) {
    private val lock = Mutex()
    private var token: String? = null
    private var tokenTime = 0L

    private suspend fun token(force: Boolean): String = lock.withLock {
        val now = System.currentTimeMillis()
        token?.takeIf { !force && now - tokenTime < 12 * 60 * 60 * 1000L }?.let { return@withLock it }
        val json = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url("$BASE/v2/auth/temporary").build()).execute().use { r ->
                if (!r.isSuccessful) throw ApiException("Couldn't connect to Redgifs (${r.code}).")
                JSONObject(r.body!!.string())
            }
        }
        json.getString("token").also { token = it; tokenTime = now }
    }

    private suspend fun get(pathAndQuery: String): String {
        for (attempt in 0..1) {
            val tok = token(force = attempt > 0)
            val result: String? = withContext(Dispatchers.IO) {
                val req = Request.Builder().url(BASE + pathAndQuery).header("Authorization", "Bearer $tok").build()
                http.newCall(req).execute().use { r ->
                    when {
                        r.code == 401 && attempt == 0 -> null // token expired / IP changed: get a new one
                        r.code == 429 -> throw ApiException("Redgifs rate limit hit — wait a minute.")
                        r.code == 404 -> throw ApiException("Not found.")
                        r.code == 403 || r.code == 451 -> throw ApiException(
                            "Redgifs refused access (${r.code}). It may be blocked where your VPN server is — try a different US state."
                        )
                        !r.isSuccessful -> throw ApiException("Redgifs error ${r.code}")
                        else -> r.body!!.string()
                    }
                }
            }
            if (result != null) return result
        }
        throw ApiException("Redgifs login failed.")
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
        private const val BASE = "https://api.redgifs.com"
    }
}

/** 1234567 → "1.2M". */
fun compact(n: Long): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000f)
    n >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", n / 1_000f)
    else -> n.toString()
}
