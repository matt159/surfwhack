package com.surfwhack.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reddit's public JSON (any listing URL + ".json"), no account or key. Posts become media:
 * Reddit-hosted video (HLS, with sound), images, galleries, Imgur and Redgifs links.
 */
class RedditApi(private val http: OkHttpClient, private val redgifs: RedgifsApi) {

    /** One page of a listing: [after] is Reddit's cursor for the next page (null at the end). */
    class Listing<T>(val items: List<T>, val after: String?)

    private suspend fun get(path: String, params: Map<String, String?>): JSONObject = withContext(Dispatchers.IO) {
        val url = "https://www.reddit.com$path".toHttpUrl().newBuilder().apply {
            addQueryParameter("raw_json", "1")
            params.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            when {
                r.code == 403 -> throw ApiException("Reddit refused access (403). It may be blocking this network or VPN server, or the subreddit is private/banned.")
                r.code == 404 -> throw ApiException("Not found on Reddit.")
                r.code == 429 -> throw ApiException("Reddit says too many requests. Wait a minute and press OK to retry.")
                !r.isSuccessful -> throw ApiException("Reddit error ${r.code}")
            }
            val text = r.body!!.string()
            if (text.trimStart().startsWith("<")) throw ApiException("Reddit sent a web page instead of data (it may want a login or age check on this network).")
            JSONObject(text)
        }
    }

    private fun sortPath(sort: SortMode) = when (sort) {
        SortMode.HOT -> "hot" to null
        SortMode.NEW -> "new" to null
        SortMode.TOP_WEEK -> "top" to "week"
        SortMode.TOP_MONTH -> "top" to "month"
        SortMode.TOP_ALL -> "top" to "all"
    }

    /** Posts from one or more subreddits ("a+b+c"). */
    suspend fun subreddit(subs: String, sort: SortMode, after: String?): Listing<MediaItem> {
        val (s, t) = sortPath(sort)
        return posts(get("/r/$subs/$s.json", mapOf("limit" to "100", "after" to after, "t" to t)))
    }

    suspend fun user(name: String, sort: SortMode, after: String?): Listing<MediaItem> {
        val (s, t) = sortPath(sort)
        return posts(get("/user/$name/submitted.json", mapOf("limit" to "100", "after" to after, "sort" to s, "t" to t)))
    }

    suspend fun search(text: String, sort: SortMode, after: String?): Listing<MediaItem> {
        val (s, t) = sortPath(sort)
        val order = if (s == "hot") "relevance" else s
        return posts(get("/search.json", mapOf("q" to text, "type" to "link", "include_over_18" to "on",
            "limit" to "100", "after" to after, "sort" to order, "t" to (t ?: "all"))))
    }

    suspend fun popularSubreddits(after: String?): Listing<Followable> =
        subs(get("/subreddits/popular.json", mapOf("limit" to "100", "after" to after, "include_over_18" to "on")))

    suspend fun searchSubreddits(query: String, after: String?): Listing<Followable> =
        subs(get("/subreddits/search.json", mapOf("q" to query, "limit" to "100", "after" to after, "include_over_18" to "on")))

    private fun subs(json: JSONObject): Listing<Followable> {
        val data = json.optJSONObject("data") ?: return Listing(emptyList(), null)
        val children = data.optJSONArray("children") ?: JSONArray()
        val out = ArrayList<Followable>()
        for (i in 0 until children.length()) {
            val d = children.optJSONObject(i)?.optJSONObject("data") ?: continue
            val name = d.optString("display_name")
            if (name.isEmpty()) continue
            val subscribers = d.optLong("subscribers")
            val meta = buildString {
                if (d.optBoolean("over18")) append("NSFW  ·  ")
                append(compact(subscribers)).append(" members")
                val desc = d.optString("public_description").replace('\n', ' ').trim()
                if (desc.isNotEmpty()) append("  ·  ").append(desc.take(100))
            }
            out.add(Followable(Followable.Type.NICHE, name, "r/$name", meta, ProviderId.REDDIT))
        }
        return Listing(out, data.optString("after").ifEmpty { null }.takeIf { !data.isNull("after") })
    }

    internal suspend fun posts(json: JSONObject): Listing<MediaItem> {
        val data = json.optJSONObject("data") ?: return Listing(emptyList(), null)
        val after = if (data.isNull("after")) null else data.optString("after").ifEmpty { null }
        val children = data.optJSONArray("children") ?: JSONArray()
        val parsed = ArrayList<Any>() // MediaItem, or a Redgifs id still to look up
        val pending = HashMap<String, JSONObject>()
        for (i in 0 until children.length()) {
            val outer = children.optJSONObject(i)?.optJSONObject("data") ?: continue
            if (outer.optBoolean("stickied")) continue
            // A crosspost's media lives on the original post.
            val d = outer.optJSONArray("crosspost_parent_list")?.optJSONObject(0) ?: outer
            val items = media(outer, d)
            if (items != null) parsed.addAll(items)
            else redgifsId(d)?.let { id -> parsed.add(id); pending[id] = outer }
        }
        // Redgifs links whose file names couldn't be worked out: ask Redgifs (a few at a time).
        val looked = if (pending.isEmpty()) emptyMap() else coroutineScope {
            val gate = Semaphore(4)
            pending.keys.map { id ->
                async { id to runCatching { gate.withPermit { redgifs.gif(id) } }.getOrNull() }
            }.awaitAll().toMap()
        }
        val out = parsed.mapNotNull { p ->
            when (p) {
                is MediaItem -> p
                is String -> looked[p]?.let { g -> wrap(pending.getValue(p), g, 0) }
                else -> null
            }
        }
        return Listing(out, after)
    }

    /** The post's media; null if it's a Redgifs link that needs looking up; empty if none. */
    private fun media(post: JSONObject, d: JSONObject): List<MediaItem>? {
        val url = d.optString("url_overridden_by_dest").ifEmpty { d.optString("url") }
        val domain = d.optString("domain")
        val preview = d.optJSONObject("preview")?.optJSONArray("images")?.optJSONObject(0)
        val thumb = preview?.let { smallest(it) }.orEmpty()
        val poster = preview?.optJSONObject("source")?.optString("url").orEmpty()
        val w = preview?.optJSONObject("source")?.optInt("width") ?: 0
        val h = preview?.optJSONObject("source")?.optInt("height") ?: 0

        // Reddit-hosted video: HLS has the sound; the fallback MP4 is silent.
        val rv = (d.optJSONObject("secure_media") ?: d.optJSONObject("media"))?.optJSONObject("reddit_video")
        if (d.optBoolean("is_video") && rv != null) {
            val hls = rv.optString("hls_url")
            val mp4 = rv.optString("fallback_url")
            return listOf(item(post, 0, MediaKind.VIDEO, hls.ifEmpty { mp4 }, mp4.ifEmpty { hls }, thumb, poster,
                rv.optInt("width", w), rv.optInt("height", h), rv.optBoolean("has_audio", true), rv.optDouble("duration", 0.0).toFloat()))
        }

        if (d.optBoolean("is_gallery")) {
            val meta = d.optJSONObject("media_metadata") ?: return emptyList()
            val order = d.optJSONObject("gallery_data")?.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<MediaItem>()
            for (i in 0 until minOf(order.length(), 20)) {
                val m = meta.optJSONObject(order.optJSONObject(i)?.optString("media_id").orEmpty()) ?: continue
                if (m.optString("status") != "valid") continue
                val s = m.optJSONObject("s") ?: continue
                val small = m.optJSONArray("p")?.let { p -> p.optJSONObject(minOf(2, p.length() - 1))?.optString("u") }.orEmpty()
                val mp4 = s.optString("mp4")
                val img = s.optString("u").ifEmpty { s.optString("gif") }
                if (mp4.isNotEmpty()) out += item(post, i, MediaKind.VIDEO, mp4, mp4, small, img, s.optInt("x"), s.optInt("y"), false, 0f)
                else if (img.isNotEmpty()) out += item(post, i, MediaKind.IMAGE, img, img, small.ifEmpty { img }, img, s.optInt("x"), s.optInt("y"), false, 0f)
            }
            return out
        }

        if (domain.contains("redgifs.com")) {
            // Reddit's embed thumbnail names the clip's files: .../SomeClipName-poster.jpg
            val embedThumb = (d.optJSONObject("secure_media") ?: d.optJSONObject("media"))
                ?.optJSONObject("oembed")?.optString("thumbnail_url").orEmpty()
            val name = REDGIFS_FILE.find(embedThumb)?.groupValues?.get(1)
            if (name != null) {
                val base = "https://media.redgifs.com/$name"
                return listOf(item(post, 0, MediaKind.VIDEO, "$base.mp4", "$base-mobile.mp4",
                    thumb.ifEmpty { "$base-mobile.jpg" }, "$base-poster.jpg", w, h, true, 0f))
            }
            return null
        }

        // Imgur: .gifv is really an MP4.
        if (domain.endsWith("imgur.com") && url.endsWith(".gifv")) {
            val mp4 = url.removeSuffix(".gifv") + ".mp4"
            return listOf(item(post, 0, MediaKind.VIDEO, mp4, mp4, thumb, poster, w, h, false, 0f))
        }
        val path = url.substringBefore('?').lowercase()
        if (path.endsWith(".mp4")) return listOf(item(post, 0, MediaKind.VIDEO, url, url, thumb, poster, w, h, true, 0f))
        if (path.endsWith(".gif")) {
            // Reddit converts GIFs to MP4, which plays far more smoothly.
            val gifMp4 = preview?.optJSONObject("variants")?.optJSONObject("mp4")?.optJSONObject("source")?.optString("url")
            return if (!gifMp4.isNullOrEmpty()) listOf(item(post, 0, MediaKind.VIDEO, gifMp4, gifMp4, thumb, poster, w, h, false, 0f))
            else listOf(item(post, 0, MediaKind.IMAGE, url, url, thumb.ifEmpty { url }, url, w, h, false, 0f))
        }
        if (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp") ||
            d.optString("post_hint") == "image") {
            return listOf(item(post, 0, MediaKind.IMAGE, url, if (poster.isNotEmpty()) poster else url, thumb.ifEmpty { url }, url, w, h, false, 0f))
        }
        // Any other link that Reddit made a playable preview for.
        val pv = d.optJSONObject("preview")?.optJSONObject("reddit_video_preview")
        if (pv != null) {
            val mp4 = pv.optString("fallback_url")
            val hls = pv.optString("hls_url")
            if (mp4.isNotEmpty() || hls.isNotEmpty()) return listOf(item(post, 0, MediaKind.VIDEO, hls.ifEmpty { mp4 }, mp4.ifEmpty { hls },
                thumb, poster, pv.optInt("width", w), pv.optInt("height", h), false, pv.optDouble("duration", 0.0).toFloat()))
        }
        return emptyList()
    }

    private fun redgifsId(d: JSONObject): String? {
        if (!d.optString("domain").contains("redgifs.com")) return null
        val url = d.optString("url_overridden_by_dest").ifEmpty { d.optString("url") }
        return url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/').substringBefore('.')
            .lowercase().takeIf { it.matches(Regex("[a-z]+")) }
    }

    private fun smallest(img: JSONObject): String? {
        val res = img.optJSONArray("resolutions") ?: return img.optJSONObject("source")?.optString("url")
        // ~320px wide is plenty for a grid tile.
        for (i in 0 until res.length()) {
            val r = res.optJSONObject(i) ?: continue
            if (r.optInt("width") >= 320) return r.optString("url")
        }
        return (if (res.length() > 0) res.optJSONObject(res.length() - 1)?.optString("url") else null)
            ?: img.optJSONObject("source")?.optString("url")
    }

    private fun item(
        post: JSONObject, index: Int, kind: MediaKind, hd: String, sd: String, thumb: String, poster: String,
        w: Int, h: Int, audio: Boolean, duration: Float,
    ) = MediaItem(
        id = "rd:${post.optString("id")}" + if (index > 0) ":$index" else "",
        creator = post.optString("author"),
        title = post.optString("title"),
        niches = listOf(post.optString("subreddit")),
        kind = kind,
        hdUrl = hd,
        sdUrl = sd,
        thumb = thumb,
        poster = poster.ifEmpty { thumb },
        width = w,
        height = h,
        hasAudio = audio,
        durationSec = duration,
        provider = ProviderId.REDDIT,
        creatorName = "u/" + post.optString("author"),
    )

    /** A looked-up Redgifs clip, shown as this Reddit post. */
    private fun wrap(post: JSONObject, g: MediaItem, index: Int) = g.copy(
        id = "rd:${post.optString("id")}" + if (index > 0) ":$index" else "",
        creator = post.optString("author"),
        title = post.optString("title").ifEmpty { g.title },
        niches = listOf(post.optString("subreddit")),
        tags = emptyList(),
        provider = ProviderId.REDDIT,
        creatorName = "u/" + post.optString("author"),
    )

    private companion object {
        val REDGIFS_FILE = Regex("""redgifs\.com/([A-Z][A-Za-z]+)(?:-[a-z]+)?\.(?:jpg|png|mp4)""")
    }
}

class RedditProvider(private val api: RedditApi) : Provider {
    override val id = ProviderId.REDDIT
    override val groupNoun = "subreddit"
    override val creatorNoun = "user"
    override val browseTitle = "Subreddits"
    override val canFollowCreators = true
    override val hasCreatorSearch = false
    override val browseMenuLabel = "👽  Subreddits"
    override val searchHint = "Posts across Reddit whose title matches"
    override val groupDialogTitle = "Subreddit"

    /** Page numbers → Reddit's "after" cursors, per stream. */
    private fun cursorStream(load: suspend (after: String?) -> RedditApi.Listing<MediaItem>): MediaStream {
        val afters = HashMap<Int, String?>().apply { put(1, null) }
        return MediaStream(0) { page, _ ->
            val l = load(afters[page])
            if (l.after != null) afters[page + 1] = l.after
            Page(l.items, if (l.after != null) page + 1 else null)
        }
    }

    override fun streams(source: FeedSource, prefs: Prefs, followed: List<Followable>): List<MediaStream> {
        val sort = prefs.sort
        return when (source) {
            FeedSource.Explore -> {
                if (!prefs.followingOnly) return listOf(cursorStream { api.subreddit("all", sort, it) })
                val subs = followed.filter { it.type == Followable.Type.NICHE }.map { it.id }
                val users = followed.filter { it.type == Followable.Type.CREATOR }.map { it.id }
                // Reddit combines subreddits as r/a+b+c; keep each request's URL reasonable.
                subs.chunked(30).map { chunk -> cursorStream { api.subreddit(chunk.joinToString("+"), sort, it) } } +
                    users.map { u -> cursorStream { api.user(u, sort, it) } }
            }
            is FeedSource.Niche -> listOf(cursorStream { api.subreddit(source.nicheId, sort, it) })
            is FeedSource.Creator -> listOf(cursorStream { api.user(source.username, sort, it) })
            is FeedSource.Search -> listOf(cursorStream { api.search(source.text, sort, it) })
            FeedSource.Favourites, FeedSource.History -> emptyList()
        }
    }

    private val groupAfters = HashMap<String, HashMap<Int, String?>>()

    private suspend fun pagedGroups(key: String, page: Int, load: suspend (String?) -> RedditApi.Listing<Followable>): Page<Followable> {
        val afters = groupAfters.getOrPut(key) { hashMapOf(1 to null) }
        if (page !in afters) return Page(emptyList(), null)
        val l = load(afters[page])
        if (l.after != null) afters[page + 1] = l.after
        return Page(l.items, if (l.after != null) page + 1 else null)
    }

    override suspend fun featuredGroups() = emptyList<Followable>()
    override suspend fun groups(page: Int) = pagedGroups("popular", page) { api.popularSubreddits(it) }
    override suspend fun searchGroups(query: String, page: Int) = pagedGroups("q:$query", page) { api.searchSubreddits(query, it) }
    override suspend fun searchCreators(query: String) = emptyList<Followable>()
}
