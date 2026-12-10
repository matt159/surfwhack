package com.surfwhack.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Resolves a redgifs id to a playable mp4 using redgifs' temporary (anonymous) token. */
class RedgifsApi(private val http: OkHttpClient) {
    private val lock = Mutex()
    private var token: String? = null
    private var tokenTime = 0L
    private val cache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200
    }

    private suspend fun token(force: Boolean = false): String = lock.withLock {
        val now = System.currentTimeMillis()
        token?.takeIf { !force && now - tokenTime < 20 * 60 * 60 * 1000L }?.let { return@withLock it }
        val json = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url("https://api.redgifs.com/v2/auth/temporary").build()).execute().use { r ->
                if (!r.isSuccessful) throw ApiException("Redgifs login failed (${r.code})")
                JSONObject(r.body!!.string())
            }
        }
        json.getString("token").also { token = it; tokenTime = now }
    }

    /** Returns the HD (or SD) mp4 url for [id]. */
    suspend fun resolve(id: String, preferHd: Boolean = true): String {
        synchronized(cache) { cache[id] }?.let { return it }
        var attempt = 0
        while (true) {
            val tok = token(force = attempt > 0)
            val result = withContext(Dispatchers.IO) {
                val req = Request.Builder()
                    .url("https://api.redgifs.com/v2/gifs/$id")
                    .header("Authorization", "Bearer $tok")
                    .build()
                http.newCall(req).execute().use { r ->
                    if (r.code == 401 && attempt == 0) return@use null
                    if (r.code == 404 || r.code == 410) throw ApiException("Redgifs clip was removed")
                    if (!r.isSuccessful) throw ApiException("Redgifs error ${r.code}")
                    JSONObject(r.body!!.string())
                }
            }
            if (result == null) { attempt++; continue }
            val urls = result.getJSONObject("gif").getJSONObject("urls")
            val url = (if (preferHd) urls.optString("hd") else "").ifEmpty { urls.optString("sd") }
            if (url.isEmpty()) throw ApiException("Redgifs clip has no video")
            synchronized(cache) { cache[id] = url }
            return url
        }
    }
}
