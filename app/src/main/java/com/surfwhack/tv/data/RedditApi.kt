package com.surfwhack.tv.data

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.net.URLEncoder

open class ApiException(message: String) : IOException(message)

/** Reddit refused us (rate limit / anti-bot page), as opposed to e.g. a private subreddit. */
class BlockedException(message: String) : ApiException(message)

class Listing<T>(val items: List<T>, val after: String?)

/**
 * Reads Reddit without any API key or account, the same way a browser does:
 *
 *  1. the `.json` version of normal pages on www.reddit.com,
 *  2. the same on old.reddit.com if www refuses,
 *  3. the `.rss` feed if both refuse (less detail, but rarely blocked).
 *
 * Once a source gets blocked it is skipped for a while, so we don't waste requests.
 */
class RedditApi(private val http: OkHttpClient) {
    private val hosts = listOf("https://www.reddit.com", "https://old.reddit.com")
    /** Per source (www, old, rss): time until which it's considered blocked. */
    private val blockedUntil = LongArray(3)

    private fun isBlocked(i: Int) = System.currentTimeMillis() < blockedUntil[i]
    private fun markBlocked(i: Int) { blockedUntil[i] = System.currentTimeMillis() + BLOCK_BACKOFF_MS }

    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            when {
                r.code == 429 -> throw BlockedException("Reddit rate limit hit — wait a minute and try again.")
                r.code == 404 -> throw ApiException("Not found.")
                r.code == 403 -> {
                    val body = r.body?.string().orEmpty()
                    // A private/quarantined subreddit answers with JSON; anything else is the anti-bot wall.
                    if (body.contains("\"reason\"") && (body.contains("private") || body.contains("quarantined") || body.contains("banned")))
                        throw ApiException("That subreddit is private, quarantined or banned.")
                    throw BlockedException("Reddit is refusing requests right now (403).")
                }
                !r.isSuccessful -> throw BlockedException("Reddit error ${r.code}")
            }
            r.body!!.string()
        }
    }

    /** GET a page's JSON, trying www then old.reddit. */
    private suspend fun getJson(path: String, query: String): JSONObject {
        var last: Exception = BlockedException("Reddit is refusing requests right now. Try again in a few minutes.")
        val order = hosts.indices.sortedBy { if (isBlocked(it)) 1 else 0 }
        for (i in order) {
            try {
                val text = fetchText("${hosts[i]}$path.json?raw_json=1&$query")
                if (text.trimStart().startsWith("<")) throw BlockedException("Reddit returned a web page instead of data.")
                return JSONObject(text)
            } catch (e: BlockedException) {
                markBlocked(i); last = e
            } catch (e: org.json.JSONException) {
                markBlocked(i); last = BlockedException("Reddit sent something unexpected.")
            }
        }
        throw last
    }

    suspend fun fetchPosts(subredditPath: String, sort: SortMode, after: String?, includeNsfw: Boolean): Listing<MediaItem> {
        val q = buildString {
            append("limit=100").append(sort.query)
            if (after != null) append("&after=").append(after)
            if (includeNsfw) append("&include_over_18=on")
        }
        val path = "/r/$subredditPath/${sort.path}"
        // While both JSON hosts are known to be blocked, go straight to RSS.
        if (!(isBlocked(0) && isBlocked(1))) {
            try {
                val json = getJson(path, q)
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
            } catch (e: BlockedException) {
                // fall through to RSS
            }
        }
        return try {
            fetchRss(path, q)
        } catch (e: BlockedException) {
            markBlocked(2)
            throw BlockedException("Reddit is refusing requests right now. Try again in a few minutes.")
        }
    }

    private suspend fun fetchRss(path: String, query: String): Listing<MediaItem> {
        val text = fetchText("https://www.reddit.com$path/.rss?$query")
        if (!text.trimStart().let { it.startsWith("<?xml") || it.startsWith("<feed") }) {
            throw BlockedException("Reddit returned a web page instead of a feed.")
        }
        return withContext(Dispatchers.Default) { RssParser.parse(text) }
    }

    suspend fun popularSubreddits(after: String?, includeNsfw: Boolean): Listing<SubredditInfo> {
        val q = "limit=100" + (if (after != null) "&after=$after" else "") + (if (includeNsfw) "&include_over_18=on" else "")
        return parseSubs(getJson("/subreddits/popular", q), includeNsfw)
    }

    suspend fun searchSubreddits(query: String, after: String?, includeNsfw: Boolean): Listing<SubredditInfo> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val q = "q=$enc&limit=100" + (if (after != null) "&after=$after" else "") + (if (includeNsfw) "&include_over_18=on" else "")
        return parseSubs(getJson("/subreddits/search", q), includeNsfw)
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

    companion object {
        private const val BLOCK_BACKOFF_MS = 10 * 60 * 1000L
    }
}

/**
 * Parses a subreddit's Atom/RSS feed. Each entry's HTML content has a "[link]" anchor
 * pointing at the media and usually a thumbnail <img>. RSS has no NSFW flag or gallery
 * details, so galleries are skipped and only redgifs links are treated as NSFW.
 */
object RssParser {
    private val linkRe = Regex("""<a href="([^"]+)">\[link\]</a>""")
    private val imgRe = Regex("<img src=\"([^\"]+)\"")

    fun parse(xml: String): Listing<MediaItem> {
        val out = ArrayList<MediaItem>()
        var lastId: String? = null
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(xml.reader())
        var inEntry = false
        var id = ""; var title = ""; var author = ""; var sub = ""; var permalink = ""; var content = ""
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (p.name) {
                    "entry" -> { inEntry = true; id = ""; title = ""; author = ""; sub = ""; permalink = ""; content = "" }
                    "id" -> if (inEntry) id = p.nextText()
                    "title" -> if (inEntry) title = p.nextText()
                    "name" -> if (inEntry) author = p.nextText().removePrefix("/u/")
                    "category" -> if (inEntry) sub = p.getAttributeValue(null, "term").orEmpty()
                    "link" -> if (inEntry) permalink = p.getAttributeValue(null, "href").orEmpty()
                    "content" -> if (inEntry) content = p.nextText()
                }
            } else if (event == XmlPullParser.END_TAG && p.name == "entry") {
                inEntry = false
                if (id.startsWith("t3_")) {
                    lastId = id
                    runCatching { toItem(id.removePrefix("t3_"), title, author, sub, permalink, content)?.let(out::add) }
                }
            }
            event = p.next()
        }
        return Listing(out, lastId)
    }

    private fun toItem(postId: String, title: String, author: String, sub: String, permalink: String, html: String): MediaItem? {
        val link = linkRe.find(html)?.groupValues?.get(1)?.replace("&amp;", "&") ?: return null
        val thumb = imgRe.find(html)?.groupValues?.get(1)?.replace("&amp;", "&").orEmpty()
        val lower = link.lowercase().substringBefore('?')
        val path = permalink.substringAfter("reddit.com", permalink)
        fun item(kind: MediaKind, url: String, silent: Boolean = false, redgifsId: String? = null, nsfw: Boolean = false) =
            MediaItem("${postId}_${if (redgifsId != null) "rg" else if (kind == MediaKind.VIDEO) "v" else "i"}",
                postId, sub, title, author, path, kind, url, thumb, 0, 0, nsfw, silent, redgifsId)
        return when {
            lower.contains("v.redd.it/") -> {
                val vid = link.substringAfter("v.redd.it/").substringBefore('/').substringBefore('?')
                if (vid.isEmpty()) null else item(MediaKind.VIDEO, "https://v.redd.it/$vid/HLSPlaylist.m3u8")
            }
            lower.contains("redgifs.com") -> MediaParser.redgifsId(link)?.let { item(MediaKind.VIDEO, "", redgifsId = it, nsfw = true) }
            lower.contains("imgur.com") && (lower.endsWith(".gifv") || lower.endsWith(".mp4")) ->
                item(MediaKind.VIDEO, link.replace(".gifv", ".mp4").replace("http://", "https://"), silent = true)
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") ->
                item(MediaKind.IMAGE, link.replace("http://", "https://"))
            else -> null // galleries, gifs, external sites: not enough info in RSS
        }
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
