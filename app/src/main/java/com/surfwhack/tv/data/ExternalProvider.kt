package com.surfwhack.tv.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/*
 * Building blocks for adding a site ("external provider") alongside Redgifs, 4chan and Reddit.
 *
 * To add one:
 *  1. Register its id in ProviderId's companion (Models.kt), e.g.
 *       val EXAMPLE = register("EXAMPLE", "Example", "ex:", groupLabel = { "#$it" })
 *  2. Write `class ExampleProvider(api: ...) : ExternalProvider(ProviderId.EXAMPLE)` and
 *     implement [ExternalProvider.explore] and [ExternalProvider.group] (plus any of the
 *     optional parts), using a [JsonClient] for its API. Build MediaItems with
 *     [ExternalProvider.mediaId] ids. For a site that publishes web pages rather than an
 *     API (and allows automated access), use an [HtmlClient] instead: it obeys robots.txt,
 *     paces requests, parses pages with Jsoup and pages through "next" links — its
 *     [HtmlClient.page] returns the [CursorPage]s these methods need.
 *  3. Add it to the list given to Providers in App.onCreate, and its API host to the
 *     network allowlist if the build environment has one.
 *
 * The rest comes from the app: the Source switcher and PIN, Menu → Manage sources (on/off),
 * Explore / following-only / browse / search, the Videos-Images filter, sort, deduplication,
 * "not interested" rules, favourites, history, resume and backup.
 *
 * Only use sites whose content is offered publicly by the people in it or with their
 * permission, through access the site allows (its API or pages its robots.txt permits).
 */

/** One page from a cursor-paged API: [next] fetches the page after (null at the end). */
class CursorPage<T>(val items: List<T>, val next: String?)

/**
 * JSON over HTTPS for one site's API, with the site's rate limit and readable errors.
 * Requests are sent one at a time at least [minIntervalMs] apart.
 */
class JsonClient(
    private val http: OkHttpClient,
    private val baseUrl: String,
    private val siteName: String,
    private val minIntervalMs: Long = 1_000,
    private val headers: Map<String, String> = emptyMap(),
    /** Other hosts that absolute URLs may point at (the base URL's host is always allowed). */
    private val extraHosts: Set<String> = emptySet(),
    /** If set, robots.txt is checked (and its Crawl-delay kept) before every request. */
    private val robots: RobotsGate? = null,
    /** Absolute URLs may point at any web host, not just [extraHosts] (each still obeys its robots.txt). */
    private val anyHost: Boolean = false,
    /** Headers worked out per request, e.g. a login token. */
    private val dynamicHeaders: () -> Map<String, String> = { emptyMap() },
) {
    private val baseHost = baseUrl.toHttpUrl().host

    private val gate = Mutex()
    private var lastRequestAt = 0L

    suspend fun getObject(path: String, params: Map<String, String?> = emptyMap()): JSONObject =
        parse(path, params) as? JSONObject ?: throw ApiException("$siteName sent unexpected data")

    /** Whatever the response is: a JSONObject or a JSONArray. */
    suspend fun getAny(path: String, params: Map<String, String?> = emptyMap()): Any = parse(path, params)

    suspend fun getArray(path: String, params: Map<String, String?> = emptyMap()): JSONArray =
        parse(path, params) as? JSONArray ?: throw ApiException("$siteName sent unexpected data")

    private suspend fun parse(path: String, params: Map<String, String?>): Any {
        val text = get(path, params)
        if (text.trimStart().startsWith("<")) {
            Log.w(TAG, "$siteName $path: got a web page instead of JSON")
            throw ApiException("$siteName sent a web page instead of data (it may want a login, age check or captcha on this network).")
        }
        return try {
            JSONTokener(text).nextValue()
        } catch (e: Exception) {
            Log.w(TAG, "$siteName $path: bad JSON", e)
            throw ApiException("$siteName sent data the app couldn't read")
        }
    }

    private suspend fun get(path: String, params: Map<String, String?>): String = gate.withLock {
        // Absolute URLs (e.g. a "next page" link) must stay on the allowed hosts.
        val target = if (path.startsWith("http://") || path.startsWith("https://")) path.toHttpUrl().also {
            if (!anyHost && it.host != baseHost && it.host !in extraHosts) throw ApiException("$siteName: ${it.host} isn't part of this site")
        } else (baseUrl.trimEnd('/') + "/" + path.trimStart('/')).toHttpUrl()
        val url = target.newBuilder().apply {
            params.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        val crawlDelayMs = robots?.check(url)?.crawlDelaySeconds?.let { (it * 1000).toLong() } ?: 0L
        val wait = maxOf(minIntervalMs, crawlDelayMs) - (System.currentTimeMillis() - lastRequestAt)
        if (wait > 0) delay(wait)
        try {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url(url).apply { (headers + dynamicHeaders()).forEach { (k, v) -> header(k, v) } }.build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) {
                        Log.w(TAG, "$siteName ${url.encodedPath}: HTTP ${r.code}")
                        throw ApiException(
                            when (r.code) {
                                401, 403 -> "$siteName refused access (${r.code}). It may block this network or VPN server, or need a login."
                                404 -> "Not found on $siteName."
                                429 -> "$siteName says too many requests" +
                                    (r.header("Retry-After")?.let { " (try again in ${it}s)" } ?: "") + ". Press OK to retry later."
                                in 500..599 -> "$siteName is having problems (${r.code}). Try again later."
                                else -> "$siteName error ${r.code}"
                            },
                            r.code,
                        )
                    }
                    r.body?.string() ?: throw ApiException("$siteName sent nothing")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$siteName ${url.encodedPath}: ${e.javaClass.simpleName}: ${e.message}")
            throw ApiException("Couldn't reach $siteName (${e.message ?: e.javaClass.simpleName})")
        } finally {
            lastRequestAt = System.currentTimeMillis()
        }
    }

    companion object {
        const val TAG = "SurfWhack"
    }
}

/**
 * Base for a site added to the app. Implement [explore] and [group]; the optional parts
 * (creators, search, browsing groups) have empty defaults. The feeds are built for you:
 * Explore (or the followed groups and creators when "Following only" is on), a group, a
 * creator and search, each paged by the site's cursor.
 *
 * Items whose id lacks this site's prefix, or that claim another provider, are dropped and
 * logged: ids are how the app deduplicates and stores favourites/history.
 */
abstract class ExternalProvider(final override val id: ProviderId) : Provider {
    init {
        require(id.prefix.isNotEmpty()) { "${id.name}: external providers need an id prefix" }
    }

    override val groupNoun: String get() = "category"
    override val creatorNoun: String get() = "creator"
    override val browseTitle: String get() = id.label
    override val canFollowCreators: Boolean get() = id.creatorsFollowable
    override val hasCreatorSearch: Boolean get() = false

    /** The site's main feed, for Explore with "Following only" off. */
    abstract suspend fun explore(sort: SortMode, cursor: String?): CursorPage<MediaItem>

    /** One group's feed (tag, category, board...), [groupId] as in [Followable.id]. */
    abstract suspend fun group(groupId: String, sort: SortMode, cursor: String?): CursorPage<MediaItem>

    /** One creator's feed. */
    open suspend fun creator(creatorId: String, sort: SortMode, cursor: String?): CursorPage<MediaItem> = CursorPage(emptyList(), null)

    /** Search the site's media. Without an override, search shows nothing. */
    open suspend fun search(text: String, sort: SortMode, cursor: String?): CursorPage<MediaItem> = CursorPage(emptyList(), null)

    /** Browse page: groups with no search text (first page has a null cursor). */
    open suspend fun listGroups(cursor: String?): CursorPage<Followable> = CursorPage(emptyList(), null)

    /** Browse page: groups matching [query]. */
    open suspend fun findGroups(query: String, cursor: String?): CursorPage<Followable> = CursorPage(emptyList(), null)

    override suspend fun featuredGroups(): List<Followable> = emptyList()
    override suspend fun searchCreators(query: String): List<Followable> = emptyList()

    /** An id for a media item from this site: unique across sites. */
    protected fun mediaId(siteId: String) = id.prefix + siteId

    /** A followable group or creator of this site. */
    protected fun groupOf(groupId: String, name: String = id.groupLabel(groupId), meta: String = "") =
        Followable(Followable.Type.NICHE, groupId, name, meta, id)

    protected fun creatorOf(creatorId: String, name: String = creatorId, meta: String = "") =
        Followable(Followable.Type.CREATOR, creatorId, name, meta, id)

    // ---- feeds ----------------------------------------------------------------------------

    override fun streams(source: FeedSource, prefs: Prefs, followed: List<Followable>): List<MediaStream> {
        val sort = prefs.sort
        return when (source) {
            FeedSource.Explore -> if (!prefs.followingOnly) {
                listOf(stream { explore(sort, it) })
            } else {
                followed.map { f ->
                    when (f.type) {
                        Followable.Type.NICHE -> stream { group(f.id, sort, it) }
                        Followable.Type.CREATOR -> stream { creator(f.id, sort, it) }
                    }
                }
            }
            is FeedSource.Niche -> listOf(stream { group(source.nicheId, sort, it) })
            is FeedSource.Creator -> listOf(stream { creator(source.username, sort, it) })
            is FeedSource.Search -> listOf(stream { search(source.text, sort, it) })
            FeedSource.Favourites, FeedSource.History -> emptyList()
        }
    }

    /** Turns the app's page numbers into the site's cursors, and checks every item. */
    private fun stream(load: suspend (cursor: String?) -> CursorPage<MediaItem>): MediaStream {
        val cursors = HashMap<Int, String?>().apply { put(1, null) }
        return MediaStream(0) { page, _ ->
            if (page !in cursors) return@MediaStream Page(emptyList(), null)
            val p = load(cursors[page])
            if (p.next != null) cursors[page + 1] = p.next
            Page(p.items.filter(::valid), if (p.next != null) page + 1 else null)
        }
    }

    private fun valid(m: MediaItem): Boolean {
        val ok = m.provider == id && m.id.startsWith(id.prefix) && m.id.length > id.prefix.length &&
            (m.hdUrl.isNotEmpty() || m.sdUrl.isNotEmpty())
        if (!ok) Log.w(JsonClient.TAG, "${id.name}: dropped bad item ${m.id} (provider ${m.provider})")
        return ok
    }

    // ---- browse page ----------------------------------------------------------------------

    private val groupCursors = HashMap<String, HashMap<Int, String?>>()

    private suspend fun pagedGroups(key: String, page: Int, load: suspend (String?) -> CursorPage<Followable>): Page<Followable> {
        val cursors = groupCursors.getOrPut(key) { hashMapOf(1 to null) }
        if (page !in cursors) return Page(emptyList(), null)
        val p = load(cursors[page])
        if (p.next != null) cursors[page + 1] = p.next
        return Page(p.items.filter { it.provider == id }, if (p.next != null) page + 1 else null)
    }

    override suspend fun groups(page: Int): Page<Followable> = pagedGroups("", page) { listGroups(it) }

    // ---- Menu → Browse ---------------------------------------------------------------------

    /**
     * By default Browse lists [listGroups] as tiles (with [Followable.image] as the picture),
     * each opening that group's gallery. For a deeper layout (forum → category → thread →
     * gallery), override [browse]: return [BrowseNode.folder] tiles for levels and
     * [BrowseNode.gallery] tiles for galleries, e.g. a thread tile opening
     * FeedSource.Creator(threadId, id) or FeedSource.Niche(categoryId, name, id).
     * Set [hasBrowse] false for sites with nothing to browse.
     */
    override val hasBrowse: Boolean get() = true

    override suspend fun browse(path: String, page: Int): BrowseLevel {
        if (path.isNotEmpty()) return BrowseLevel(emptyList())
        val p = groups(page)
        return BrowseLevel(p.items.map { g -> BrowseNode.gallery(g.name, g.source, g.meta, g.image, follow = g) }, p.nextPage)
    }

    override suspend fun searchGroups(query: String, page: Int): Page<Followable> =
        pagedGroups("q:$query", page) { findGroups(query, it) }
}
