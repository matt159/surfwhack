package com.surfwhack.tv.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

class ApiException(message: String) : IOException(message)

class Listing<T>(val items: List<T>, val after: String?)

/**
 * Minimal Reddit client. Uses the public JSON endpoints by default; if a Reddit
 * "installed app" client id is configured it switches to OAuth (higher rate limits,
 * fewer blocks).
 */
class RedditApi(
    private val http: OkHttpClient,
    private val prefs: Prefs,
    private val builtInClientId: String,
) {
    private val tokenLock = Mutex()
    private var token: String? = null
    private var tokenClientId: String? = null
    private var tokenExpiry = 0L

    private fun clientId(): String = prefs.redditClientId.ifBlank { builtInClientId }

    private suspend fun accessToken(): String? {
        val id = clientId()
        if (id.isBlank()) return null
        return tokenLock.withLock {
            val now = System.currentTimeMillis()
            if (token != null && tokenClientId == id && now < tokenExpiry) return@withLock token
            val body = FormBody.Builder()
                .add("grant_type", "https://oauth.reddit.com/grants/installed_client")
                .add("device_id", prefs.deviceId)
                .build()
            val auth = Base64.encodeToString("$id:".toByteArray(), Base64.NO_WRAP)
            val req = Request.Builder()
                .url("https://www.reddit.com/api/v1/access_token")
                .header("Authorization", "Basic $auth")
                .post(body)
                .build()
            val json = withContext(Dispatchers.IO) {
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw ApiException("Reddit login failed (${r.code}). Check the client id.")
                    JSONObject(r.body!!.string())
                }
            }
            token = json.getString("access_token")
            tokenClientId = id
            tokenExpiry = now + (json.optLong("expires_in", 3600) - 120) * 1000
            token
        }
    }

    private suspend fun getJson(pathAndQuery: String): JSONObject {
        val tok = accessToken()
        val base = if (tok != null) "https://oauth.reddit.com" else "https://www.reddit.com"
        // Public endpoints need ".json" on the path; OAuth ones don't care.
        val path = pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', "")
        val url = buildString {
            append(base).append(path)
            if (tok == null) append(".json")
            append("?raw_json=1")
            if (query.isNotEmpty()) append('&').append(query)
        }
        val req = Request.Builder().url(url).apply {
            if (tok != null) header("Authorization", "Bearer $tok")
        }.build()
        return withContext(Dispatchers.IO) {
            http.newCall(req).execute().use { r ->
                when {
                    r.code == 429 -> throw ApiException("Reddit rate limit hit — wait a minute (adding a Reddit client id in Settings helps).")
                    r.code == 403 -> throw ApiException("Reddit refused the request (403). The subreddit may be private or quarantined, or Reddit is blocking anonymous access — try adding a client id in Settings.")
                    r.code == 404 -> throw ApiException("Not found.")
                    !r.isSuccessful -> throw ApiException("Reddit error ${r.code}")
                }
                val text = r.body!!.string()
                if (text.trimStart().startsWith("<")) throw ApiException("Reddit returned a web page instead of data (probably blocked). Try adding a client id in Settings.")
                JSONObject(text)
            }
        }
    }

    suspend fun fetchPosts(subredditPath: String, sort: SortMode, after: String?, includeNsfw: Boolean): Listing<MediaItem> {
        val q = buildString {
            append("limit=100").append(sort.query)
            if (after != null) append("&after=").append(after)
            if (includeNsfw) append("&include_over_18=on")
        }
        val json = getJson("/r/$subredditPath/${sort.path}?$q")
        return withContext(Dispatchers.Default) {
            val data = json.getJSONObject("data")
            val children = data.optJSONArray("children") ?: JSONArray()
            val out = ArrayList<MediaItem>(children.length())
            for (i in 0 until children.length()) {
                val post = children.getJSONObject(i).optJSONObject("data") ?: continue
                runCatching { MediaParser.parse(post, out) }
            }
            Listing(out, data.optString("after").takeIf { it.isNotEmpty() && it != "null" })
        }
    }

    suspend fun popularSubreddits(after: String?, includeNsfw: Boolean): Listing<SubredditInfo> {
        val q = "limit=100" + (if (after != null) "&after=$after" else "") + (if (includeNsfw) "&include_over_18=on" else "")
        return parseSubs(getJson("/subreddits/popular?$q"), includeNsfw)
    }

    suspend fun searchSubreddits(query: String, after: String?, includeNsfw: Boolean): Listing<SubredditInfo> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val q = "q=$enc&limit=100" + (if (after != null) "&after=$after" else "") + (if (includeNsfw) "&include_over_18=on" else "")
        return parseSubs(getJson("/subreddits/search?$q"), includeNsfw)
    }

    private suspend fun parseSubs(json: JSONObject, includeNsfw: Boolean) = withContext(Dispatchers.Default) {
        val data = json.getJSONObject("data")
        val children = data.optJSONArray("children") ?: JSONArray()
        val out = ArrayList<SubredditInfo>()
        for (i in 0 until children.length()) {
            val d = children.getJSONObject(i).optJSONObject("data") ?: continue
            val nsfw = d.optBoolean("over18")
            if (nsfw && !includeNsfw) continue
            val name = d.optString("display_name")
            if (name.isEmpty() || name.startsWith("u_")) continue
            out.add(SubredditInfo(name, d.optString("title"), d.optLong("subscribers"), nsfw))
        }
        Listing(out, data.optString("after").takeIf { it.isNotEmpty() && it != "null" })
    }
}

/** Turns a reddit post JSON into zero or more [MediaItem]s. */
object MediaParser {
    private const val MAX_IMAGE_WIDTH = 1920
    private const val THUMB_WIDTH = 480

    fun parse(postIn: JSONObject, out: MutableList<MediaItem>) {
        if (postIn.optBoolean("stickied")) return
        // Crossposts carry their media on the parent post.
        val post = postIn.optJSONArray("crosspost_parent_list")?.optJSONObject(0)?.takeIf {
            postIn.optJSONObject("secure_media") == null && postIn.optJSONObject("preview") == null && !postIn.optBoolean("is_gallery")
        } ?: postIn

        val base = Base(
            postId = postIn.optString("id"),
            subreddit = postIn.optString("subreddit"),
            title = postIn.optString("title"),
            author = postIn.optString("author"),
            permalink = postIn.optString("permalink"),
            nsfw = postIn.optBoolean("over_18"),
        )
        val url = post.optString("url_overridden_by_dest").ifEmpty { post.optString("url") }
        val domain = post.optString("domain").lowercase()
        val preview = post.optJSONObject("preview")
        val (thumb, pw, ph) = previewImage(preview, THUMB_WIDTH)

        // 1. Reddit-hosted video
        val rv = post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("media")?.optJSONObject("reddit_video")
        if (rv != null) {
            val v = rv.optString("hls_url").ifEmpty { rv.optString("fallback_url") }
            if (v.isNotEmpty()) {
                out.add(base.item("v", MediaKind.VIDEO, v, thumb, rv.optInt("width", pw), rv.optInt("height", ph), silent = rv.optBoolean("is_gif")))
                return
            }
        }

        // 2. Redgifs
        if (domain.contains("redgifs.com") || url.contains("redgifs.com")) {
            val id = redgifsId(url) ?: return
            val (rgThumb, w, h) = previewImage(preview, THUMB_WIDTH)
            out.add(base.item("rg", MediaKind.VIDEO, "", rgThumb, w, h, redgifsId = id))
            return
        }

        // 3. Gallery
        if (post.optBoolean("is_gallery")) {
            val meta = post.optJSONObject("media_metadata") ?: return
            val items = post.optJSONObject("gallery_data")?.optJSONArray("items") ?: return
            for (i in 0 until items.length()) {
                val mediaId = items.getJSONObject(i).optString("media_id")
                val m = meta.optJSONObject(mediaId) ?: continue
                if (m.optString("status") != "valid") continue
                val s = m.optJSONObject("s") ?: continue
                val previews = m.optJSONArray("p")
                val small = pickRes(previews, THUMB_WIDTH)?.optString("u") ?: s.optString("u")
                if (m.optString("e") == "AnimatedImage") {
                    val mp4 = s.optString("mp4")
                    if (mp4.isNotEmpty()) out.add(base.item("g$i", MediaKind.VIDEO, mp4, small, s.optInt("x"), s.optInt("y"), silent = true))
                } else {
                    val big = if (s.optInt("x") <= MAX_IMAGE_WIDTH) s.optString("u")
                    else pickRes(previews, MAX_IMAGE_WIDTH)?.optString("u") ?: s.optString("u")
                    if (big.isNotEmpty()) out.add(base.item("g$i", MediaKind.IMAGE, big, small, s.optInt("x"), s.optInt("y")))
                }
            }
            return
        }

        // 4. Gif-like things that reddit already transcoded to video
        val rvp = preview?.optJSONObject("reddit_video_preview")
        if (rvp != null && (url.endsWith(".gif") || url.endsWith(".gifv") || post.optString("post_hint") == "link")) {
            val v = rvp.optString("hls_url").ifEmpty { rvp.optString("fallback_url") }
            if (v.isNotEmpty()) {
                out.add(base.item("v", MediaKind.VIDEO, v, thumb, rvp.optInt("width"), rvp.optInt("height"), silent = rvp.optBoolean("is_gif", true)))
                return
            }
        }

        // 5. imgur gifv -> mp4
        if (domain.contains("imgur.com") && (url.endsWith(".gifv") || url.endsWith(".mp4"))) {
            out.add(base.item("v", MediaKind.VIDEO, url.replace(".gifv", ".mp4").replace("http://", "https://"), thumb, pw, ph, silent = true))
            return
        }

        // 6. Plain gif: prefer the mp4 variant (far cheaper to play than decoding a gif)
        val img0 = preview?.optJSONArray("images")?.optJSONObject(0)
        if (url.lowercase().substringBefore('?').endsWith(".gif")) {
            val mp4 = img0?.optJSONObject("variants")?.optJSONObject("mp4")?.optJSONObject("source")?.optString("url")
            if (!mp4.isNullOrEmpty()) out.add(base.item("v", MediaKind.VIDEO, mp4, thumb, pw, ph, silent = true))
            return
        }

        // 7. Image
        val isImage = post.optString("post_hint") == "image" ||
            url.lowercase().substringBefore('?').let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") }
        if (isImage) {
            val src = img0?.optJSONObject("source")
            val full = when {
                src == null -> url
                src.optInt("width") <= MAX_IMAGE_WIDTH -> src.optString("url")
                else -> pickRes(img0.optJSONArray("resolutions"), MAX_IMAGE_WIDTH, key = "width")?.optString("url") ?: src.optString("url")
            }
            if (full.isNotEmpty()) out.add(base.item("i", MediaKind.IMAGE, full, thumb.ifEmpty { full }, src?.optInt("width") ?: 0, src?.optInt("height") ?: 0))
        }
    }

    private class Base(val postId: String, val subreddit: String, val title: String, val author: String, val permalink: String, val nsfw: Boolean) {
        fun item(suffix: String, kind: MediaKind, url: String, thumb: String, w: Int, h: Int, silent: Boolean = false, redgifsId: String? = null) =
            MediaItem("${postId}_$suffix", postId, subreddit, title, author, permalink, kind, url, thumb, w, h, nsfw, silent, redgifsId)
    }

    /** Returns (url, width, height) of the preview image closest to [targetWidth]. */
    private fun previewImage(preview: JSONObject?, targetWidth: Int): Triple<String, Int, Int> {
        val img = preview?.optJSONArray("images")?.optJSONObject(0) ?: return Triple("", 0, 0)
        val src = img.optJSONObject("source")
        val w = src?.optInt("width") ?: 0
        val h = src?.optInt("height") ?: 0
        val r = pickRes(img.optJSONArray("resolutions"), targetWidth, key = "width")
        return Triple(r?.optString("url") ?: src?.optString("url") ?: "", w, h)
    }

    /** Smallest resolution at least [target] wide, or the largest available. */
    private fun pickRes(arr: JSONArray?, target: Int, key: String = "x"): JSONObject? {
        if (arr == null || arr.length() == 0) return null
        var best: JSONObject? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            best = o
            if (o.optInt(key) >= target) return o
        }
        return best
    }

    fun redgifsId(url: String): String? {
        // e.g. https://www.redgifs.com/watch/somegifname, https://v3.redgifs.com/watch/x,
        //      https://i.redgifs.com/i/somegifname.jpg, https://www.redgifs.com/ifr/x
        val path = url.substringAfter("redgifs.com/", "").substringBefore('?').substringBefore('#').trimEnd('/')
        if (path.isEmpty()) return null
        val last = path.substringAfterLast('/')
        val id = last.substringBefore('.').substringBefore('-').lowercase()
        return id.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() } }
    }
}
