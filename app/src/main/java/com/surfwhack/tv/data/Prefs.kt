package com.surfwhack.tv.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.io.File

/** Settings, followed niches/creators and favourite media. Everything is local to the device. */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("surfwhack", Context.MODE_PRIVATE)
    private val favFile = File(context.filesDir, "favourites_redgifs.json")

    // ---- settings -------------------------------------------------------------------------

    /** Explore page shows only followed niches & creators. */
    var followingOnly: Boolean
        get() = sp.getBoolean("followingOnly", false)
        set(v) = sp.edit().putBoolean("followingOnly", v).apply()

    var mediaFilter: MediaFilter
        get() = runCatching { MediaFilter.valueOf(sp.getString("mediaFilter", null)!!) }.getOrDefault(MediaFilter.ALL)
        set(v) = sp.edit().putString("mediaFilter", v.name).apply()

    var sort: SortMode
        get() = runCatching { SortMode.valueOf(sp.getString("sort", null)!!) }.getOrDefault(SortMode.HOT)
        set(v) = sp.edit().putString("sort", v.name).apply()

    var gridView: Boolean
        get() = sp.getBoolean("gridView", false)
        set(v) = sp.edit().putBoolean("gridView", v).apply()

    /** Full-quality video; off = the lighter "mobile" encodes. */
    var preferHd: Boolean
        get() = sp.getBoolean("preferHd", true)
        set(v) = sp.edit().putBoolean("preferHd", v).apply()

    /** Zoom media to fill the screen (crops portrait clips) instead of fitting. */
    var fillScreen: Boolean
        get() = sp.getBoolean("fillScreen", false)
        set(v) = sp.edit().putBoolean("fillScreen", v).apply()

    var autoAdvance: Boolean
        get() = sp.getBoolean("autoAdvance", false)
        set(v) = sp.edit().putBoolean("autoAdvance", v).apply()

    /** How long an image stays on screen before auto-scroll moves on. */
    var imageSeconds: Int
        get() = sp.getInt("imageSeconds", 7)
        set(v) = sp.edit().putInt("imageSeconds", v).apply()

    var muted: Boolean
        get() = sp.getBoolean("muted", false)
        set(v) = sp.edit().putBoolean("muted", v).apply()

    // ---- passcode -------------------------------------------------------------------------
    // Only a salted SHA-256 of the passcode is stored, never the digits themselves.

    val hasPasscode: Boolean
        get() = !sp.getString("pcHash", null).isNullOrEmpty()

    /** Digit count, so the keypad can check as soon as enough digits are entered. */
    val passcodeLength: Int
        get() = sp.getInt("pcLen", 0)

    fun setPasscode(code: String) {
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        sp.edit()
            .putString("pcSalt", saltHex)
            .putString("pcHash", hash(saltHex, code))
            .putInt("pcLen", code.length)
            .apply()
    }

    fun checkPasscode(code: String): Boolean {
        val salt = sp.getString("pcSalt", null) ?: return false
        val stored = sp.getString("pcHash", null) ?: return false
        return java.security.MessageDigest.isEqual(stored.toByteArray(), hash(salt, code).toByteArray())
    }

    fun clearPasscode() {
        sp.edit().remove("pcSalt").remove("pcHash").remove("pcLen").apply()
    }

    private fun hash(saltHex: String, code: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((saltHex + ":" + code).toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ---- followed niches & creators ("starred") --------------------------------------------

    private var followCache: MutableList<Followable>? = null

    /** In the order they were followed. */
    val followed: List<Followable>
        get() = followList().toList()

    private fun followList(): MutableList<Followable> = followCache ?: run {
        val arr = runCatching { JSONArray(sp.getString("followed", "[]")) }.getOrDefault(JSONArray())
        val list = mutableListOf<Followable>()
        for (i in 0 until arr.length()) runCatching { list.add(Followable.fromJson(arr.getJSONObject(i))) }
        list.also { followCache = it }
    }

    fun isFollowed(f: Followable) = followList().any { it.storeKey == f.storeKey }

    /** Toggles following; returns the new state. */
    fun toggleFollow(f: Followable): Boolean {
        val list = followList()
        val idx = list.indexOfFirst { it.storeKey == f.storeKey }
        val now = if (idx >= 0) { list.removeAt(idx); false } else { list.add(f.copy(meta = "")); true }
        sp.edit().putString("followed", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
        return now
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
