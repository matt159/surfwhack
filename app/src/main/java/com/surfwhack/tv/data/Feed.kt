package com.surfwhack.tv.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * An endless list of media for one [FeedSource]. Lives in [FeedStore] so position and
 * loaded pages survive navigating away and back.
 */
class Feed(
    val source: FeedSource,
    private val reddit: RedditApi,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
) {
    fun interface Listener { fun onFeedChanged(feed: Feed) }

    val items = ArrayList<MediaItem>()
    private val seen = HashSet<String>()
    var position = 0
    var after: String? = null; private set
    var endReached = false; private set
    var error: String? = null; private set
    val isLoading get() = job?.isActive == true
    private var job: Job? = null
    private val listeners = LinkedHashSet<Listener>()

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
    private fun notifyChanged() = listeners.toList().forEach { it.onFeedChanged(this) }

    val title: String
        get() = when (source) {
            FeedSource.Explore -> if (prefs.starredOnly) "Starred" else "Explore"
            FeedSource.Favourites -> "Favourites"
            is FeedSource.Subreddit -> "r/" + source.name
        }

    /** Load another page unless one is already loading. */
    fun loadMore() {
        if (isLoading || endReached) return
        if (source == FeedSource.Favourites) {
            items.clear(); seen.clear()
            prefs.favourites.filter(::accept).forEach { if (seen.add(it.key)) items.add(it) }
            endReached = true
            error = if (items.isEmpty()) "No favourites yet. Press OK on any media and choose ♥ Favourite." else null
            notifyChanged()
            return
        }
        val path = when (source) {
            FeedSource.Explore -> if (prefs.starredOnly) {
                val stars = prefs.starred
                if (stars.isEmpty()) {
                    error = "You haven't starred any subreddits yet.\nOpen the menu (◀) → Subreddits to star some, or turn off \"Starred only\"."
                    endReached = true
                    notifyChanged()
                    return
                }
                stars.joinToString("+")
            } else "popular"
            is FeedSource.Subreddit -> source.name
            else -> return
        }
        error = null
        job = scope.launch {
            try {
                // Keep paging until we actually gained some visible media (filters can drop a lot).
                var added = 0
                var pages = 0
                while (added < 8 && pages < 5 && !endReached) {
                    val page = reddit.fetchPosts(path, prefs.sort, after, prefs.showNsfw)
                    pages++
                    after = page.after
                    if (after == null) endReached = true
                    for (m in page.items) {
                        if (accept(m) && seen.add(m.key)) { items.add(m); added++ }
                    }
                    if (added > 0) notifyChanged()
                }
                if (items.isEmpty() && endReached) error = "No ${filterNoun()} found here."
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: "Couldn't load media"
            } finally {
                job = null
                notifyChanged()
            }
        }
        notifyChanged()
    }

    private fun filterNoun() = when (prefs.mediaFilter) {
        MediaFilter.ALL -> "videos or images"
        MediaFilter.VIDEOS -> "videos"
        MediaFilter.IMAGES -> "images"
    }

    private fun accept(m: MediaItem): Boolean {
        if (m.nsfw && !prefs.showNsfw) return false
        return when (prefs.mediaFilter) {
            MediaFilter.ALL -> true
            MediaFilter.VIDEOS -> m.kind == MediaKind.VIDEO
            MediaFilter.IMAGES -> m.kind == MediaKind.IMAGE
        }
    }

    /** Ask for more when the user gets near the end. */
    fun ensureAhead(index: Int, ahead: Int = 10) {
        if (index >= items.size - ahead) loadMore()
    }

    fun retry() {
        error = null
        endReached = false
        loadMore()
    }

    fun reset() {
        job?.cancel(); job = null
        items.clear(); seen.clear()
        position = 0; after = null; endReached = false; error = null
        notifyChanged()
        loadMore()
    }
}

/** Holds feeds by source id. Subreddit feeds are kept in a small LRU. */
class FeedStore(private val reddit: RedditApi, private val prefs: Prefs, private val scope: CoroutineScope) {
    private val feeds = object : LinkedHashMap<String, Feed>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Feed>): Boolean =
            size > 12 && eldest.key.startsWith("r/")
    }

    fun get(source: FeedSource): Feed = feeds.getOrPut(source.id) {
        Feed(source, reddit, prefs, scope).also { it.loadMore() }
    }

    /** Settings changed (filter, sort, nsfw, starred-only...): start every feed over. */
    fun resetAll() {
        feeds.values.forEach { it.reset() }
    }

    fun reset(source: FeedSource) {
        feeds[source.id]?.reset()
    }
}
