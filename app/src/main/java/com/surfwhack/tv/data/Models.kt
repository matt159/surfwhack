package com.surfwhack.tv.data

import org.json.JSONObject

enum class MediaKind { IMAGE, VIDEO }

/**
 * One piece of displayable media. A reddit gallery post is expanded into several of these.
 */
data class MediaItem(
    val key: String,
    val postId: String,
    val subreddit: String,
    val title: String,
    val author: String,
    val permalink: String,
    val kind: MediaKind,
    /** Image URL or video URL (HLS/mp4). Empty for redgifs items until resolved. */
    val url: String,
    /** Small preview used in the grid and as a placeholder while full media loads. */
    val thumb: String,
    val width: Int,
    val height: Int,
    val nsfw: Boolean,
    /** Silent looping clip (gif converted to mp4) rather than a real video. */
    val silent: Boolean = false,
    /** Non-null when the media lives on redgifs and has to be resolved at play time. */
    val redgifsId: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("postId", postId); put("subreddit", subreddit)
        put("title", title); put("author", author); put("permalink", permalink)
        put("kind", kind.name); put("url", url); put("thumb", thumb)
        put("width", width); put("height", height); put("nsfw", nsfw)
        put("silent", silent); if (redgifsId != null) put("redgifsId", redgifsId)
    }

    companion object {
        fun fromJson(o: JSONObject) = MediaItem(
            key = o.getString("key"),
            postId = o.optString("postId"),
            subreddit = o.optString("subreddit"),
            title = o.optString("title"),
            author = o.optString("author"),
            permalink = o.optString("permalink"),
            kind = runCatching { MediaKind.valueOf(o.getString("kind")) }.getOrDefault(MediaKind.IMAGE),
            url = o.optString("url"),
            thumb = o.optString("thumb"),
            width = o.optInt("width"),
            height = o.optInt("height"),
            nsfw = o.optBoolean("nsfw"),
            silent = o.optBoolean("silent"),
            redgifsId = if (o.has("redgifsId")) o.getString("redgifsId") else null,
        )
    }
}

data class SubredditInfo(
    val name: String,
    val title: String,
    val subscribers: Long,
    val nsfw: Boolean,
)

enum class MediaFilter(val label: String) { ALL("Videos & images"), VIDEOS("Videos only"), IMAGES("Images only") }

enum class SortMode(val label: String, val path: String, val query: String) {
    HOT("Hot", "hot", ""),
    TOP_DAY("Top today", "top", "&t=day"),
    TOP_WEEK("Top this week", "top", "&t=week"),
    TOP_ALL("Top all time", "top", "&t=all"),
    NEW("New", "new", ""),
}

/** Where a feed's media comes from. */
sealed class FeedSource {
    /** Main explore page: r/popular, or the starred subreddits when "starred only" is on. */
    data object Explore : FeedSource()
    data class Subreddit(val name: String) : FeedSource()
    data object Favourites : FeedSource()

    val id: String
        get() = when (this) {
            Explore -> "explore"
            Favourites -> "favourites"
            is Subreddit -> "r/" + name.lowercase()
        }

    companion object {
        fun fromId(id: String): FeedSource = when {
            id == "explore" -> Explore
            id == "favourites" -> Favourites
            id.startsWith("r/") -> Subreddit(id.removePrefix("r/"))
            else -> Explore
        }
    }
}
