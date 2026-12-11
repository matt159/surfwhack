package com.surfwhack.tv.data

import org.json.JSONArray
import org.json.JSONObject

enum class MediaKind { IMAGE, VIDEO }

/** A site the app can browse. [prefix] keeps ids from different sites apart. */
enum class ProviderId(val label: String, val prefix: String) {
    REDGIFS("Redgifs", ""),
    FOURCHAN("4chan", "4c:"),
    REDDIT("Reddit", "rd:");

    /** How a niche / board / subreddit id is shown. */
    fun groupLabel(id: String) = when (this) {
        REDGIFS -> nicheName(id)
        FOURCHAN -> "/$id/"
        REDDIT -> "r/$id"
    }

    /** How a creator / user id is shown. */
    fun creatorLabel(id: String) = when (this) {
        REDGIFS -> "@$id"
        FOURCHAN -> "/${id.substringBefore('/')}/ thread"
        REDDIT -> "u/$id"
    }

    companion object {
        /** Splits a stored id into its provider and the rest. */
        fun split(id: String): Pair<ProviderId, String> =
            entries.firstOrNull { it.prefix.isNotEmpty() && id.startsWith(it.prefix) }
                ?.let { it to id.removePrefix(it.prefix) } ?: (REDGIFS to id)
    }
}

/** One clip or image, from any provider. */
data class MediaItem(
    val id: String,
    /** Redgifs: username. 4chan: "board/threadNo". */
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
    val provider: ProviderId = ProviderId.REDGIFS,
    /** How to show [creator]; empty means "@creator". */
    val creatorName: String = "",
    /** 4chan: how many posts in the thread reply to this one (not saved; it changes). */
    val replies: Int = 0,
) {
    val key get() = id
    val creatorDisplay get() = creatorName.ifEmpty { "@$creator" }
    /** The feed for "more from this creator / thread". */
    val creatorSource get() = FeedSource.Creator(creator, provider)
    /** Redgifs creators can be followed; 4chan threads expire, so they can't. */
    val canFollowCreator get() = provider != ProviderId.FOURCHAN
    val creatorFollowable get() = Followable(Followable.Type.CREATOR, creator, creator, provider = provider)
    /** "More from @creator" / "More from this thread". */
    val moreLabel get() = if (provider == ProviderId.FOURCHAN) "More from this thread" else "More from $creatorDisplay"
    /** Niche name, or "/board/" for 4chan. */
    fun groupName(n: String) = provider.groupLabel(n)
    fun groupFollowable(n: String) = Followable(Followable.Type.NICHE, n, provider.groupLabel(n), provider = provider)
    val portrait get() = height > width

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("creator", creator); put("title", title)
        put("niches", JSONArray(niches)); put("tags", JSONArray(tags)); put("kind", kind.name)
        put("hd", hdUrl); put("sd", sdUrl); put("thumb", thumb); put("poster", poster)
        put("w", width); put("h", height); put("audio", hasAudio); put("dur", durationSec.toDouble())
        put("provider", provider.name); if (creatorName.isNotEmpty()) put("creatorName", creatorName)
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
            provider = runCatching { ProviderId.valueOf(o.getString("provider")) }.getOrDefault(ProviderId.REDGIFS),
            creatorName = o.optString("creatorName"),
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
data class Followable(
    val type: Type,
    val id: String,
    val name: String,
    val meta: String = "",
    val provider: ProviderId = ProviderId.REDGIFS,
) {
    /** NICHE = a Redgifs niche or a 4chan board; CREATOR = a Redgifs creator or a 4chan thread. */
    enum class Type { NICHE, CREATOR }

    val display get() = if (type == Type.CREATOR && provider != ProviderId.FOURCHAN) provider.creatorLabel(name) else name
    val source: FeedSource
        get() = if (type == Type.CREATOR) FeedSource.Creator(id, provider) else FeedSource.Niche(id, name, provider)
    val storeKey get() = "${provider.prefix}${type.name}:${id.lowercase()}"

    fun toJson() = JSONObject().apply {
        put("type", type.name); put("id", id); put("name", name); put("provider", provider.name)
    }

    companion object {
        fun fromJson(o: JSONObject) = Followable(
            runCatching { Type.valueOf(o.getString("type")) }.getOrDefault(Type.NICHE),
            o.getString("id"), o.optString("name", o.getString("id")),
            provider = runCatching { ProviderId.valueOf(o.getString("provider")) }.getOrDefault(ProviderId.REDGIFS),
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
    data class Niche(val nicheId: String, val name: String, val provider: ProviderId = ProviderId.REDGIFS) : FeedSource()
    data class Creator(val username: String, val provider: ProviderId = ProviderId.REDGIFS) : FeedSource()
    data class Search(val text: String, val provider: ProviderId = ProviderId.REDGIFS) : FeedSource()
    data object Favourites : FeedSource()
    /** Recently watched, newest first. */
    data object History : FeedSource()

    val id: String
        get() = when (this) {
            Explore -> "explore"
            Favourites -> "favourites"
            History -> "history"
            is Niche -> provider.prefix + "n/$nicheId/$name"
            is Creator -> provider.prefix + "u/" + username.lowercase()
            is Search -> provider.prefix + "s/$text"
        }

    val title: String
        get() = when (this) {
            Explore -> "Explore"
            Favourites -> "Favourites"
            History -> "History"
            is Niche -> name
            is Creator -> provider.creatorLabel(username)
            is Search -> "\"$text\""
        }

    /** Lists kept on the device rather than fetched from Redgifs. */
    val isLocal get() = this == Favourites || this == History

    companion object {
        fun fromId(fullId: String): FeedSource {
            val (p, id) = ProviderId.split(fullId)
            return when {
                id == "favourites" -> Favourites
                id == "history" -> History
                id.startsWith("n/") -> id.removePrefix("n/").let { Niche(it.substringBefore('/'), it.substringAfter('/', it), p) }
                id.startsWith("u/") -> Creator(id.removePrefix("u/"), p)
                id.startsWith("s/") -> Search(id.removePrefix("s/"), p)
                else -> Explore
            }
        }
    }
}

/** "just-boobs" → "Just Boobs" (niche ids are slugs of their names). */
fun nicheName(id: String): String =
    id.split('-').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

/** "Not interested": hides every clip from a creator, in a niche, or with a tag. */
data class BlockRule(val type: Type, val value: String, val provider: ProviderId = ProviderId.REDGIFS) {
    enum class Type(val label: String) { CREATOR("Creator"), NICHE("Niche"), TAG("Tag") }

    val key get() = "${provider.prefix}${type.name}:${value.lowercase()}"
    val display get() = when {
        provider == ProviderId.FOURCHAN && type == Type.NICHE -> "4chan /$value/"
        provider == ProviderId.FOURCHAN && type == Type.CREATOR -> "4chan thread /${value.substringBefore('/')}/ ${value.substringAfter('/')}"
        provider == ProviderId.REDDIT && type != Type.TAG -> if (type == Type.NICHE) "r/$value" else "u/$value"
        type == Type.CREATOR -> "@$value"
        type == Type.NICHE -> "# ${nicheName(value)}"
        else -> "tag: $value"
    }

    fun matches(m: MediaItem): Boolean = m.provider == provider && when (type) {
        Type.CREATOR -> m.creator.equals(value, ignoreCase = true)
        Type.NICHE -> m.niches.any { it.equals(value, ignoreCase = true) }
        Type.TAG -> m.tags.any { it.equals(value, ignoreCase = true) }
    }

    fun toJson() = JSONObject().apply { put("type", type.name); put("value", value); put("provider", provider.name) }

    companion object {
        fun fromJson(o: JSONObject) = BlockRule(
            runCatching { Type.valueOf(o.getString("type")) }.getOrDefault(Type.TAG), o.getString("value"),
            runCatching { ProviderId.valueOf(o.getString("provider")) }.getOrDefault(ProviderId.REDGIFS),
        )
    }
}
