package com.surfwhack.tv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * An endless list of media for one [FeedSource]. Lives in [FeedStore] so position and
 * loaded pages survive navigating away and back.
 *
 * A feed is made of one or more [Stream]s (e.g. a niche's videos and its images, or every
 * followed creator) whose pages are interleaved.
 */
class Feed(
    val source: FeedSource,
    private val api: RedgifsApi,
    private val prefs: Prefs,
    private val history: History,
    private val scope: CoroutineScope,
) {
    fun interface Listener { fun onFeedChanged(feed: Feed) }

    private class Stream(val count: Int, val fetch: suspend (page: Int, count: Int) -> Page<MediaItem>) {
        var nextPage: Int? = 1
    }

    val items = ArrayList<MediaItem>()
    private val seen = HashSet<String>()
    var position = 0
    /** Bumped whenever items are removed or inserted anywhere but the end. */
    var structureVersion = 0; private set
    var endReached = false; private set
    var error: String? = null; private set
    val isLoading get() = job?.isActive == true
    private var job: Job? = null
    private var streams: List<Stream>? = null
    private var rotate = 0
    private val listeners = LinkedHashSet<Listener>()

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
    private fun notifyChanged() = listeners.toList().forEach { it.onFeedChanged(this) }

    val title: String
        get() = if (source == FeedSource.Explore && prefs.followingOnly) "Following" else source.title

    /** Which Redgifs content types to ask for: "g" videos, "i" images. */
    private fun types(): List<String> = when (prefs.mediaFilter) {
        MediaFilter.VIDEOS -> listOf("g")
        MediaFilter.IMAGES -> listOf("i")
        MediaFilter.ALL -> listOf("g", "i")
    }

    /** Images are rarer; in mixed mode ask for fewer of them so videos dominate. */
    private fun countFor(type: String, base: Int) =
        if (type == "i" && prefs.mediaFilter == MediaFilter.ALL) (base / 4).coerceAtLeast(5) else base

    private fun buildStreams(): List<Stream>? {
        val sort = prefs.sort
        return when (val s = source) {
            FeedSource.Favourites, FeedSource.History -> null
            FeedSource.Explore -> if (prefs.followingOnly) {
                val followed = prefs.followed
                if (followed.isEmpty()) return emptyList()
                val per = (60 / followed.size).coerceIn(8, 30)
                followed.flatMap { f ->
                    when (f.type) {
                        Followable.Type.NICHE -> types().map { t -> Stream(countFor(t, per)) { p, c -> api.niche(f.id, sort, t, p, c) } }
                        Followable.Type.CREATOR -> listOf(
                            Stream(per) { p, c -> api.creator(f.id, sort, creatorType(), p, c) }
                        )
                    }
                }
            } else {
                buildList {
                    if (sort == SortMode.HOT && prefs.mediaFilter != MediaFilter.IMAGES) add(Stream(100) { _, _ -> api.trending() })
                    types().forEach { t -> add(Stream(countFor(t, 80)) { p, c -> api.search(null, sort, t, p, c) }) }
                }
            }
            is FeedSource.Niche -> types().map { t -> Stream(countFor(t, 80)) { p, c -> api.niche(s.nicheId, sort, t, p, c) } }
            is FeedSource.Creator -> listOf(Stream(80) { p, c -> api.creator(s.username, sort, creatorType(), p, c) })
            is FeedSource.Search -> types().map { t -> Stream(countFor(t, 80)) { p, c -> api.search(s.text, sort, t, p, c) } }
        }
    }

    /** Creator feeds mix types by default, so only pass a type when filtering. */
    private fun creatorType(): String? = when (prefs.mediaFilter) {
        MediaFilter.ALL -> null
        MediaFilter.VIDEOS -> "g"
        MediaFilter.IMAGES -> "i"
    }

    /** Load another page unless one is already loading. */
    fun loadMore() {
        if (isLoading || endReached) return
        if (source.isLocal) {
            items.clear(); seen.clear()
            var list = if (source == FeedSource.Favourites) prefs.favourites else history.items
            if (source == FeedSource.Favourites && prefs.shuffle) list = list.shuffled()
            list.filter(::accept).forEach { if (seen.add(it.key)) items.add(it) }
            pinned?.let { p -> items.indexOfFirst { it.key == p.key }.takeIf { it >= 0 }?.let { position = it } }
            pinned = null
            endReached = true
            error = when {
                items.isNotEmpty() -> null
                source == FeedSource.Favourites -> "No favourites yet. Press OK on any clip and choose ♥ Favourite."
                else -> "Nothing watched yet."
            }
            notifyChanged()
            return
        }
        val all = streams ?: buildStreams().orEmpty().also { streams = it }
        if (all.isEmpty()) {
            endReached = true
            error = "You aren't following any niches or creators yet.\n" +
                "Open the menu (◀) → Niches & creators to follow some, or turn off \"Following only\"."
            notifyChanged()
            return
        }
        error = null
        job = scope.launch {
            try {
                var added = 0
                var rounds = 0
                while (added < 8 && rounds < 4) {
                    rounds++
                    val active = all.filter { it.nextPage != null }
                    if (active.isEmpty()) { endReached = true; break }
                    // Fetch from at most 6 streams per round, rotating, so following many
                    // creators doesn't fire dozens of requests at once.
                    val batch = if (active.size <= 6) active else List(6) { active[(rotate + it) % active.size] }.also { rotate += 6 }
                    var lastError: Exception? = null
                    val pages = coroutineScope {
                        batch.map { st ->
                            async {
                                try {
                                    st.fetch(st.nextPage!!, st.count).also { st.nextPage = it.nextPage }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    lastError = e
                                    st.nextPage = null
                                    null
                                }
                            }
                        }.awaitAll()
                    }
                    if (pages.all { it == null } && lastError != null) throw lastError!!
                    // Interleave the pages so no single source dominates a stretch of the feed.
                    val lists = pages.map { it?.items.orEmpty() }
                    val longest = lists.maxOfOrNull { it.size } ?: 0
                    val batch = ArrayList<MediaItem>()
                    for (i in 0 until longest) for (l in lists) {
                        val m = l.getOrNull(i) ?: continue
                        if (accept(m) && seen.add(m.key)) batch.add(m)
                    }
                    if (prefs.shuffle && source == FeedSource.Explore && prefs.followingOnly) batch.shuffle()
                    items.addAll(batch)
                    added += batch.size
                    if (added > 0) notifyChanged()
                }
                if (all.none { it.nextPage != null }) endReached = true
                if (items.isEmpty() && endReached) error = "Nothing found here."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Couldn't load"
            } finally {
                job = null
                notifyChanged()
            }
        }
        notifyChanged()
    }

    private fun accept(m: MediaItem): Boolean {
        val typeOk = when (prefs.mediaFilter) {
            MediaFilter.ALL -> true
            MediaFilter.VIDEOS -> m.kind == MediaKind.VIDEO
            MediaFilter.IMAGES -> m.kind == MediaKind.IMAGE
        }
        if (!typeOk) return false
        // Your own lists are shown as they are; browsing feeds respect "not interested".
        if (source.isLocal) return true
        if (prefs.isBlocked(m)) return false
        // The pinned resume clip is allowed back even though it was seen.
        if (source == FeedSource.Explore && prefs.hideSeen && history.isSeen(m.id) && m.key != pinnedKey) return false
        return true
    }

    /** Resume: show [item] first (remote feeds) or start at it (local lists). */
    private var pinned: MediaItem? = null
    private var pinnedKey: String? = null

    fun pin(item: MediaItem) {
        pinnedKey = item.key
        if (source.isLocal) {
            val idx = items.indexOfFirst { it.key == item.key }
            if (idx >= 0) position = idx else pinned = item
        } else if (seen.add(item.key)) {
            items.add(0, item)
            position = 0
            structureVersion++
        }
        notifyChanged()
    }

    /** "Not interested": drop matching items, keeping the position on the same clip if possible. */
    fun removeWhere(pred: (MediaItem) -> Boolean) {
        if (source.isLocal) return
        var before = 0
        val keep = ArrayList<MediaItem>(items.size)
        items.forEachIndexed { i, m -> if (pred(m)) { if (i < position) before++ } else keep.add(m) }
        if (keep.size == items.size) return
        items.clear(); items.addAll(keep)
        structureVersion++
        position = (position - before).coerceIn(0, (items.size - 1).coerceAtLeast(0))
        notifyChanged()
        ensureAhead(position)
    }

    /** Ask for more when the user gets near the end. */
    fun ensureAhead(index: Int, ahead: Int = 10) {
        if (index >= items.size - ahead) loadMore()
    }

    fun retry() {
        error = null
        endReached = false
        streams?.forEach { if (it.nextPage == null) it.nextPage = 1 }
        if (items.isEmpty()) streams = null
        loadMore()
    }

    fun reset() {
        job?.cancel(); job = null
        items.clear(); seen.clear()
        streams = null; rotate = 0
        structureVersion++
        position = 0; endReached = false; error = null
        notifyChanged()
        loadMore()
    }
}

/** Holds feeds by source id. Niche/creator/search feeds are kept in a small LRU. */
class FeedStore(
    private val api: RedgifsApi,
    private val prefs: Prefs,
    private val history: History,
    private val scope: CoroutineScope,
) {
    private val feeds = object : LinkedHashMap<String, Feed>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Feed>): Boolean =
            size > 12 && eldest.key != "explore" && eldest.key != "favourites" && eldest.key != "history"
    }

    fun get(source: FeedSource): Feed = feeds.getOrPut(source.id) {
        Feed(source, api, prefs, history, scope).also { it.loadMore() }
    }

    /** Settings changed (filter, sort, following-only...): start every feed over. */
    fun resetAll() {
        feeds.values.forEach { it.reset() }
    }

    fun reset(source: FeedSource) {
        feeds[source.id]?.reset()
    }

    /** Drop items matching a new "not interested" rule from every loaded feed. */
    fun removeEverywhere(pred: (MediaItem) -> Boolean) {
        feeds.values.toList().forEach { it.removeWhere(pred) }
    }
}
