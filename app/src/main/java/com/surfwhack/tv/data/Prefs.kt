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
    /** Which site Explore and the browse page use. */
    var provider: ProviderId
        get() = ProviderId.find(sp.getString("provider", null) ?: "")?.takeIf { isProviderEnabled(it) } ?: ProviderId.REDGIFS
        set(v) = sp.edit().putString("provider", v.name).apply()

    /** Sources turned off in Menu → Manage sources (by [ProviderId.name]). Redgifs can't be. */
    var disabledProviders: Set<String>
        get() = sp.getStringSet("disabledProviders", null)?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("disabledProviders", v - ProviderId.REDGIFS.name).apply()

    fun isProviderEnabled(id: ProviderId) = id == ProviderId.REDGIFS || id.name !in disabledProviders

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

    /** Skip clips already watched (not applied to Favourites / History). */
    var hideSeen: Boolean
        get() = sp.getBoolean("hideSeen", true)
        set(v) = sp.edit().putBoolean("hideSeen", v).apply()

    /** Random order for Favourites and the following-only Explore page. */
    var shuffle: Boolean
        get() = sp.getBoolean("shuffle", false)
        set(v) = sp.edit().putBoolean("shuffle", v).apply()

    /** Re-open on the feed and clip you were last watching. */
    var resume: Boolean
        get() = sp.getBoolean("resume", true)
        set(v) = sp.edit().putBoolean("resume", v).apply()

    /** Minutes without a button press before the app locks itself (0 = never). Needs a passcode. */
    /** Look for a new version when the app opens (at most every few hours). */
    var autoUpdateCheck: Boolean
        get() = sp.getBoolean("autoUpdateCheck", true)
        set(v) = sp.edit().putBoolean("autoUpdateCheck", v).apply()
    var lastUpdateCheck: Long
        get() = sp.getLong("lastUpdateCheck", 0)
        set(v) = sp.edit().putLong("lastUpdateCheck", v).apply()
    /** A build the user said "skip" to; don't offer it again. */
    var skippedVersion: Int
        get() = sp.getInt("skippedVersion", 0)
        set(v) = sp.edit().putInt("skippedVersion", v).apply()

    var autoLockMinutes: Int
        get() = sp.getInt("autoLockMinutes", 0)
        set(v) = sp.edit().putInt("autoLockMinutes", v).apply()

    /** Feed the user was last watching (for "pick up where you left off"). */
    var lastSourceId: String?
        get() = sp.getString("lastSource", null)
        set(v) = sp.edit().putString("lastSource", v).apply()

    // ---- not interested ---------------------------------------------------------------------

    private var blockCache: MutableList<BlockRule>? = null

    val blocked: List<BlockRule>
        get() = blockList().toList()

    private fun blockList(): MutableList<BlockRule> = blockCache ?: run {
        val arr = runCatching { JSONArray(sp.getString("blocked", "[]")) }.getOrDefault(JSONArray())
        val list = mutableListOf<BlockRule>()
        for (i in 0 until arr.length()) runCatching { list.add(BlockRule.fromJson(arr.getJSONObject(i))) }
        list.also { blockCache = it }
    }

    fun isBlocked(m: MediaItem) = blockList().any { it.matches(m) }

    fun addBlock(rule: BlockRule) {
        val list = blockList()
        if (list.none { it.key == rule.key }) { list.add(rule); saveBlocks() }
    }

    fun removeBlock(rule: BlockRule) {
        if (blockList().removeAll { it.key == rule.key }) saveBlocks()
    }

    private fun saveBlocks() {
        sp.edit().putString("blocked", JSONArray().apply { blockList().forEach { put(it.toJson()) } }.toString()).apply()
    }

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

    /** Adds favourites that aren't there yet (backup restore). Returns how many were new. */
    fun addFavourites(items: List<MediaItem>): Int {
        val list = favList()
        val have = list.mapTo(HashSet()) { it.key }
        val fresh = items.filter { have.add(it.key) }
        if (fresh.isEmpty()) return 0
        list.addAll(fresh)
        saveFavourites()
        return fresh.size
    }

    fun isFavourite(item: MediaItem) = favList().any { it.key == item.key }

    /** Toggles a favourite; newest favourites go first. Returns the new state. */
    fun toggleFavourite(item: MediaItem): Boolean {
        val list = favList()
        val idx = list.indexOfFirst { it.key == item.key }
        val now = if (idx >= 0) { list.removeAt(idx); false } else { list.add(0, item); true }
        saveFavourites()
        return now
    }

    private fun saveFavourites() {
        val json = JSONArray().apply { favList().forEach { put(it.toJson()) } }.toString()
        runCatching {
            val tmp = File(favFile.parentFile, favFile.name + ".tmp")
            tmp.writeText(json)
            tmp.renameTo(favFile)
        }
    }
}
