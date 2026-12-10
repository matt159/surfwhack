package com.surfwhack.tv.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Settings, starred subreddits and favourite media. Everything is local to the device. */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("surfwhack", Context.MODE_PRIVATE)
    private val favFile = File(context.filesDir, "favourites.json")

    // ---- settings -------------------------------------------------------------------------

    var starredOnly: Boolean
        get() = sp.getBoolean("starredOnly", false)
        set(v) = sp.edit().putBoolean("starredOnly", v).apply()

    var mediaFilter: MediaFilter
        get() = runCatching { MediaFilter.valueOf(sp.getString("mediaFilter", null)!!) }.getOrDefault(MediaFilter.ALL)
        set(v) = sp.edit().putString("mediaFilter", v.name).apply()

    var sort: SortMode
        get() = runCatching { SortMode.valueOf(sp.getString("sort", null)!!) }.getOrDefault(SortMode.HOT)
        set(v) = sp.edit().putString("sort", v.name).apply()

    var gridView: Boolean
        get() = sp.getBoolean("gridView", false)
        set(v) = sp.edit().putBoolean("gridView", v).apply()

    var showNsfw: Boolean
        get() = sp.getBoolean("showNsfw", false)
        set(v) = sp.edit().putBoolean("showNsfw", v).apply()

    var autoAdvance: Boolean
        get() = sp.getBoolean("autoAdvance", false)
        set(v) = sp.edit().putBoolean("autoAdvance", v).apply()

    var muted: Boolean
        get() = sp.getBoolean("muted", false)
        set(v) = sp.edit().putBoolean("muted", v).apply()

    var redditClientId: String
        get() = sp.getString("redditClientId", "") ?: ""
        set(v) = sp.edit().putString("redditClientId", v.trim()).apply()

    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("deviceId", it).apply()
        }

    // ---- starred subreddits ---------------------------------------------------------------

    private var starredCache: MutableList<String>? = null

    /** Starred subreddit names in the order they were starred, original casing kept. */
    val starred: List<String>
        get() = starredList().toList()

    private fun starredList(): MutableList<String> = starredCache ?: run {
        val arr = runCatching { JSONArray(sp.getString("starred", "[]")) }.getOrDefault(JSONArray())
        MutableList(arr.length()) { arr.getString(it) }.also { starredCache = it }
    }

    fun isStarred(name: String) = starredList().any { it.equals(name, ignoreCase = true) }

    /** Toggles a subreddit's star; returns the new state. */
    fun toggleStar(name: String): Boolean {
        val list = starredList()
        val idx = list.indexOfFirst { it.equals(name, ignoreCase = true) }
        val nowStarred = if (idx >= 0) { list.removeAt(idx); false } else { list.add(name); true }
        sp.edit().putString("starred", JSONArray(list).toString()).apply()
        return nowStarred
    }

    // ---- favourite media ------------------------------------------------------------------

    private var favCache: MutableList<MediaItem>? = null

    val favourites: List<MediaItem>
        get() = favList().toList()

    private fun favList(): MutableList<MediaItem> = favCache ?: run {
        val list = mutableListOf<MediaItem>()
        runCatching {
            if (favFile.exists()) {
                val arr = JSONArray(favFile.readText())
                for (i in 0 until arr.length()) list.add(MediaItem.fromJson(arr.getJSONObject(i)))
            }
        }
        list.also { favCache = it }
    }

    fun isFavourite(item: MediaItem) = favList().any { it.key == item.key }

    /** Toggles a favourite; newest favourites go first. Returns the new state. */
    fun toggleFavourite(item: MediaItem): Boolean {
        val list = favList()
        val idx = list.indexOfFirst { it.key == item.key }
        val now = if (idx >= 0) { list.removeAt(idx); false } else { list.add(0, item); true }
        val json = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
        runCatching {
            val tmp = File(favFile.parentFile, favFile.name + ".tmp")
            tmp.writeText(json)
            tmp.renameTo(favFile)
        }
        return now
    }
}
