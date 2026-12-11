package com.surfwhack.tv.data

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * One paged source of media inside a feed; a feed interleaves several.
 * [ranked]: the feed keeps everything not yet viewed sorted by [MediaItem.replies].
 */
class MediaStream(
    val count: Int,
    val ranked: Boolean = false,
    val fetch: suspend MediaStream.(page: Int, count: Int) -> Page<MediaItem>,
) {
    var nextPage: Int? = 1
    /** Set by the feed while fetching: report slow progress ("12/20 threads"). */
    var onProgress: ((String) -> Unit)? = null
    fun progress(text: String) { onProgress?.invoke(text) }
}

/** A site the app can browse: where feeds come from and how its niches/boards are listed. */
interface Provider {
    val id: ProviderId

    /** Words used in the UI: "niche"/"board", "creator"/"thread". */
    val groupNoun: String
    val creatorNoun: String
    /** Title of the browse page. */
    val browseTitle: String
    /** Whether creators/threads can be followed and searched. */
    val canFollowCreators: Boolean
    val hasCreatorSearch: Boolean

    // Wording for the menu, browse page and viewer. The defaults suit most sites.
    /** Menu row that opens the browse page. */
    val browseMenuLabel: String get() = "📂  $browseTitle"
    /** Heading above [featuredGroups] on the browse page. */
    val featuredTitle: String get() = "Popular ${groupNoun}s"
    /** Second line of the browse page's "search" row. */
    val searchHint: String get() = "Posts whose title matches"
    /** Title of the viewer's list of a clip's groups. */
    val groupDialogTitle: String get() = groupNoun.replaceFirstChar { it.uppercase() }
    /** Viewer button that lists the clip's groups ([first] is the first one). */
    fun groupButtonLabel(first: String): String = id.groupLabel(first) + "…"

    /**
     * Streams for a remote feed. [followed] is this provider's follow list. Returns an empty
     * list when Explore is following-only and nothing is followed.
     */
    fun streams(source: FeedSource, prefs: Prefs, followed: List<Followable>): List<MediaStream>

    /** Menu → Browse: whether this site has a browsable layout ([browse]). */
    val hasBrowse: Boolean get() = false

    /**
     * One level of Menu → Browse. [path] is "" for the top level, otherwise a tile's
     * [BrowseNode.path]; [page] counts from 1 for levels that load more as you scroll.
     */
    suspend fun browse(path: String, page: Int): BrowseLevel = BrowseLevel(emptyList())

    /**
     * The playable version of [item], for sources whose feeds list items before their media
     * URL is known (extensions with a "detail" page). Throws [ApiException] if it can't be found.
     */
    suspend fun resolve(item: MediaItem): MediaItem = item

    /** [resolve]'s answer if it's already known (no request needed), else null. */
    fun resolvedNow(item: MediaItem): MediaItem? = if (item.detailUrl.isEmpty()) item else null

    /** Shown at the top of the browse page with no search text. */
    suspend fun featuredGroups(): List<Followable>
    suspend fun groups(page: Int): Page<Followable>
    suspend fun searchGroups(query: String, page: Int): Page<Followable>
    suspend fun searchCreators(query: String): List<Followable>
}

class RedgifsProvider(private val api: RedgifsApi) : Provider {
    override val id = ProviderId.REDGIFS
    override val groupNoun = "niche"
    override val creatorNoun = "creator"
    override val browseTitle = "Niches & creators"
    override val canFollowCreators = true
    override val hasCreatorSearch = true
    override val browseMenuLabel = "#  Niches & creators"
    override val featuredTitle = "Trending niches"
    override val searchHint = "Clips whose tags or description match"
    override val groupDialogTitle = "Niches"
    override fun groupButtonLabel(first: String) = "# Niches…"

    override fun streams(source: FeedSource, prefs: Prefs, followed: List<Followable>): List<MediaStream> {
        val sort = prefs.sort
        val filter = prefs.mediaFilter
        val types = when (filter) {
            MediaFilter.VIDEOS -> listOf("g")
            MediaFilter.IMAGES -> listOf("i")
            MediaFilter.ALL -> listOf("g", "i")
        }
        // Images are rarer; in mixed mode ask for fewer of them so videos dominate.
        fun countFor(type: String, base: Int) = if (type == "i" && filter == MediaFilter.ALL) (base / 4).coerceAtLeast(5) else base
        // Creator feeds mix types by default, so only pass a type when filtering.
        val creatorType = when (filter) { MediaFilter.ALL -> null; MediaFilter.VIDEOS -> "g"; MediaFilter.IMAGES -> "i" }

        return when (source) {
            FeedSource.Explore -> if (prefs.followingOnly) {
                if (followed.isEmpty()) return emptyList()
                val per = (60 / followed.size).coerceIn(8, 30)
                followed.flatMap { f ->
                    when (f.type) {
                        Followable.Type.NICHE -> types.map { t -> MediaStream(countFor(t, per)) { p, c -> api.niche(f.id, sort, t, p, c) } }
                        Followable.Type.CREATOR -> listOf(MediaStream(per) { p, c -> api.creator(f.id, sort, creatorType, p, c) })
                    }
                }
            } else buildList {
                if (sort == SortMode.HOT && filter != MediaFilter.IMAGES) add(MediaStream(100) { _, _ -> api.trending() })
                types.forEach { t -> add(MediaStream(countFor(t, 80)) { p, c -> api.search(null, sort, t, p, c) }) }
            }
            is FeedSource.Niche -> types.map { t -> MediaStream(countFor(t, 80)) { p, c -> api.niche(source.nicheId, sort, t, p, c) } }
            is FeedSource.Creator -> listOf(MediaStream(80) { p, c -> api.creator(source.username, sort, creatorType, p, c) })
            is FeedSource.Search -> types.map { t -> MediaStream(countFor(t, 80)) { p, c -> api.search(source.text, sort, t, p, c) } }
            FeedSource.Favourites, FeedSource.History -> emptyList()
        }
    }

    // ---- Menu → Browse: niches → a niche (its clips, top creators, related niches) ----------

    override val hasBrowse = true

    override suspend fun browse(path: String, page: Int): BrowseLevel = when {
        path.isEmpty() -> {
            val trending = runCatching { api.trendingNiches() }.getOrDefault(emptyList())
            BrowseLevel(
                listOf(
                    BrowseNode.folder("🔥  Trending niches", "trending", "What's popular right now", trending.firstOrNull()?.image.orEmpty()),
                    BrowseNode.folder("📚  All niches", "all", "Most popular first", trending.getOrNull(1)?.image.orEmpty()),
                )
            )
        }
        path == "trending" -> BrowseLevel(api.trendingNiches().map(::nicheTile))
        path == "all" -> api.niches(page).let { BrowseLevel(it.items.map(::nicheTile), it.nextPage) }
        path.startsWith("niche:") -> nichePage(path.removePrefix("niche:"))
        else -> BrowseLevel(emptyList())
    }

    private fun nicheTile(n: Followable) = BrowseNode.folder(n.name, "niche:${n.id}", n.meta, n.image, follow = n)

    private suspend fun nichePage(id: String): BrowseLevel = coroutineScope {
        val info = async { runCatching { api.nicheInfo(id) }.getOrNull() }
        val creators = async { runCatching { api.nicheTopCreators(id) }.getOrDefault(emptyList()) }
        val related = async { runCatching { api.relatedNiches(id) }.getOrDefault(emptyList()) }
        val i = info.await() ?: RedgifsApi.NicheInfo(id, nicheName(id), "", "")
        val niche = Followable(Followable.Type.NICHE, id, i.name)
        val nodes = ArrayList<BrowseNode>()
        nodes += BrowseNode.gallery("▶  All ${i.name} clips", FeedSource.Niche(id, i.name), i.description.take(120), i.cover, follow = niche)
        creators.await().takeIf { it.isNotEmpty() }?.let { list ->
            nodes += BrowseNode.heading("Top creators")
            list.forEach { c -> nodes += BrowseNode.gallery(c.display, c.source, c.meta, c.image, follow = c) }
        }
        related.await().takeIf { it.isNotEmpty() }?.let { list ->
            nodes += BrowseNode.heading("Related niches")
            list.forEach { nodes += nicheTile(it) }
        }
        BrowseLevel(nodes)
    }

    override suspend fun featuredGroups() = api.trendingNiches()
    override suspend fun groups(page: Int) = api.niches(page)
    override suspend fun searchGroups(query: String, page: Int) = api.searchNiches(query, page)
    override suspend fun searchCreators(query: String) = api.searchCreators(query, 1).items
}

/**
 * Every source the app has, by id. Built once in [com.surfwhack.tv.App]; adding a source is
 * one more entry in that list. Redgifs must be included: it's the default.
 */
class Providers(all: List<Provider>) {
    private val map: MutableMap<ProviderId, Provider> = LinkedHashMap<ProviderId, Provider>().apply {
        all.forEach { p ->
            require(p.id !in this) { "Two providers for ${p.id}" }
            put(p.id, p)
        }
        require(ProviderId.REDGIFS in this) { "Redgifs provider is required" }
    }

    /** In [ProviderId] registration order. */
    val all: List<Provider> get() = ProviderId.entries.mapNotNull { map[it] }

    /** The provider for [id]; Redgifs if the app has none for it (e.g. data from an old build). */
    operator fun get(id: ProviderId): Provider = map[id] ?: map.getValue(ProviderId.REDGIFS)

    fun has(id: ProviderId) = id in map

    /** Adds or replaces a source while the app runs (installed extensions). */
    fun put(p: Provider) {
        require(p.id != ProviderId.REDGIFS) { "Redgifs can't be replaced" }
        map[p.id] = p
    }

    /** Removes a source added with [put] (uninstalled extension). */
    fun remove(id: ProviderId) {
        if (id != ProviderId.REDGIFS) map.remove(id)
    }

    /** The sources turned on in Menu → Manage sources, in Source-switcher order. */
    fun enabled(prefs: Prefs): List<Provider> = all.filter { prefs.isProviderEnabled(it.id) }

    /** Which provider a feed belongs to (Explore follows the menu setting). */
    fun of(source: FeedSource, prefs: Prefs): Provider = get(
        when (source) {
            is FeedSource.Niche -> source.provider
            is FeedSource.Creator -> source.provider
            is FeedSource.Search -> source.provider
            else -> prefs.provider
        }
    )
}
