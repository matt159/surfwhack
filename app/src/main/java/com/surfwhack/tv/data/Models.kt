package com.surfwhack.tv.data

import org.json.JSONArray
import org.json.JSONObject

enum class MediaKind { IMAGE, VIDEO }

/** One Redgifs clip or image. */
data class MediaItem(
    val id: String,
    val creator: String,
    /** Description, or the tags when there's no description. */
    val title: String,
    val niches: List<String>,
    val tags: List<String> = emptyList(),
    val kind: MediaKind,
    /** Full quality video (mp4) or large image. */
    val hdUrl: String,
    /** Lower quality video / medium image. */
    val sdUrl: String,
    /** Small still used in the grid and as a placeholder. */
    val thumb: String,
    /** Full-size still for videos (shown until the first frame renders). */
    val poster: String,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
    val durationSec: Float,
) {
    val key get() = id
    val portrait get() = height > width

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("creator", creator); put("title", title)
        put("niches", JSONArray(niches)); put("tags", JSONArray(tags)); put("kind", kind.name)
        put("hd", hdUrl); put("sd", sdUrl); put("thumb", thumb); put("poster", poster)
        put("w", width); put("h", height); put("audio", hasAudio); put("dur", durationSec.toDouble())
    }

    companion object {
        fun fromJson(o: JSONObject) = MediaItem(
            id = o.getString("id"),
            creator = o.optString("creator"),
            title = o.optString("title"),
            niches = o.optJSONArray("niches").strings(),
            tags = o.optJSONArray("tags").strings(),
            kind = runCatching { MediaKind.valueOf(o.getString("kind")) }.getOrDefault(MediaKind.VIDEO),
            hdUrl = o.optString("hd"),
            sdUrl = o.optString("sd"),
            thumb = o.optString("thumb"),
            poster = o.optString("poster"),
            width = o.optInt("w"),
            height = o.optInt("h"),
            hasAudio = o.optBoolean("audio"),
            durationSec = o.optDouble("dur", 0.0).toFloat(),
        )

        /** Parses one entry of a Redgifs `gifs` array. */
        fun fromRedgifs(g: JSONObject): MediaItem? {
            val id = g.optString("id").ifEmpty { return null }
            val urls = g.optJSONObject("urls") ?: return null
            val kind = if (g.optInt("type", 1) == 2) MediaKind.IMAGE else MediaKind.VIDEO
            val hd = urls.optString("hd")
            val sd = urls.optString("sd")
            if (hd.isEmpty() && sd.isEmpty()) return null
            val tags = g.optJSONArray("tags").strings()
            val desc = g.optString("description").takeIf { it.isNotBlank() && it != "null" }
                ?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            return MediaItem(
                id = id,
                creator = g.optString("userName"),
                title = desc ?: tags.joinToString(" · "),
                niches = g.optJSONArray("niches").strings(),
                tags = tags,
                kind = kind,
                hdUrl = hd.ifEmpty { sd },
                sdUrl = sd.ifEmpty { hd },
                thumb = urls.optString("thumbnail").ifEmpty { urls.optString("poster") },
                poster = urls.optString("poster").ifEmpty { urls.optString("thumbnail") },
                width = g.optInt("width"),
                height = g.optInt("height"),
                hasAudio = g.optBoolean("hasAudio"),
                durationSec = g.optDouble("duration", 0.0).toFloat(),
            )
        }
    }
}

fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return List(length()) { optString(it) }.filter { it.isNotEmpty() && it != "null" }
}

/** A niche (topic feed) or creator the user can follow (the "star"). */
data class Followable(val type: Type, val id: String, val name: String, val meta: String = "") {
    enum class Type { NICHE, CREATOR }

    val display get() = if (type == Type.CREATOR) "@$name" else name
    val source: FeedSource get() = if (type == Type.CREATOR) FeedSource.Creator(id) else FeedSource.Niche(id, name)
    val storeKey get() = "${type.name}:${id.lowercase()}"

    fun toJson() = JSONObject().apply { put("type", type.name); put("id", id); put("name", name) }

    companion object {
        fun fromJson(o: JSONObject) = Followable(
            runCatching { Type.valueOf(o.getString("type")) }.getOrDefault(Type.NICHE),
            o.getString("id"), o.optString("name", o.getString("id")),
        )
    }
}

enum class MediaFilter(val label: String) { ALL("Videos & images"), VIDEOS("Videos only"), IMAGES("Images only") }

enum class SortMode(val label: String) {
    HOT("Trending"),
    TOP_WEEK("Top this week"),
    TOP_MONTH("Top this month"),
    TOP_ALL("Top all time"),
    NEW("Newest"),
}

/** Where a feed's media comes from. */
sealed class FeedSource {
    /** Main explore page: trending, or the followed niches/creators when "following only" is on. */
    data object Explore : FeedSource()
    data class Niche(val nicheId: String, val name: String) : FeedSource()
    data class Creator(val username: String) : FeedSource()
    data class Search(val text: String) : FeedSource()
    data object Favourites : FeedSource()
    /** Recently watched, newest first. */
    data object History : FeedSource()

    val id: String
        get() = when (this) {
            Explore -> "explore"
            Favourites -> "favourites"
            History -> "history"
            is Niche -> "n/$nicheId/$name"
            is Creator -> "u/" + username.lowercase()
            is Search -> "s/$text"
        }

    val title: String
        get() = when (this) {
            Explore -> "Explore"
            Favourites -> "Favourites"
            History -> "History"
            is Niche -> name
            is Creator -> "@$username"
            is Search -> "\"$text\""
        }

    /** Lists kept on the device rather than fetched from Redgifs. */
    val isLocal get() = this == Favourites || this == History

    companion object {
        fun fromId(id: String): FeedSource = when {
            id == "favourites" -> Favourites
            id == "history" -> History
            id.startsWith("n/") -> id.removePrefix("n/").let { Niche(it.substringBefore('/'), it.substringAfter('/', it)) }
            id.startsWith("u/") -> Creator(id.removePrefix("u/"))
            id.startsWith("s/") -> Search(id.removePrefix("s/"))
            else -> Explore
        }
    }
}

/** "just-boobs" → "Just Boobs" (niche ids are slugs of their names). */
fun nicheName(id: String): String =
    id.split('-').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

/** "Not interested": hides every clip from a creator, in a niche, or with a tag. */
data class BlockRule(val type: Type, val value: String) {
    enum class Type(val label: String) { CREATOR("Creator"), NICHE("Niche"), TAG("Tag") }

    val key get() = "${type.name}:${value.lowercase()}"
    val display get() = when (type) {
        Type.CREATOR -> "@$value"
        Type.NICHE -> "# ${nicheName(value)}"
        Type.TAG -> "tag: $value"
    }

    fun matches(m: MediaItem): Boolean = when (type) {
        Type.CREATOR -> m.creator.equals(value, ignoreCase = true)
        Type.NICHE -> m.niches.any { it.equals(value, ignoreCase = true) }
        Type.TAG -> m.tags.any { it.equals(value, ignoreCase = true) }
    }

    fun toJson() = JSONObject().apply { put("type", type.name); put("value", value) }

    companion object {
        fun fromJson(o: JSONObject) = BlockRule(
            runCatching { Type.valueOf(o.getString("type")) }.getOrDefault(Type.TAG), o.getString("value"),
        )
    }
}
