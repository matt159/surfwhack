package com.surfwhack.tv.data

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
    private val map: Map<ProviderId, Provider> = LinkedHashMap<ProviderId, Provider>().apply {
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
