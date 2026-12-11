package com.surfwhack.tv.data

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Self-update from the APK that CI publishes on the repo's main branch. The app can't
 * install silently: [download] fetches the APK and the caller hands it to the system installer.
 */
class Updater(private val context: Context, private val http: OkHttpClient) {

    class Release(val versionCode: Int, val versionName: String)

    val installedVersion: Int by lazy {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        PackageInfoCompat.getLongVersionCode(info).toInt()
    }

    /** The published build, or null if it isn't newer than this one. */
    suspend fun check(): Release? = withContext(Dispatchers.IO) {
        // The query string gets past the CDN's cached copy.
        val req = Request.Builder().url("$BASE/version.json?t=${System.currentTimeMillis() / 60_000}").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Update check failed (${r.code})")
            val o = JSONObject(r.body!!.string())
            val rel = Release(o.getInt("versionCode"), o.optString("versionName"))
            if (rel.versionCode > installedVersion) rel else null
        }
    }

    /** Downloads the published APK, reporting 0–100. Returns the file to install. */
    suspend fun download(progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val part = File(dir, "SurfWhack.apk.part")
        val out = File(dir, "SurfWhack.apk")
        val req = Request.Builder().url("$BASE/SurfWhack.apk?t=${System.currentTimeMillis() / 60_000}").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download failed (${r.code})")
            val body = r.body!!
            val total = body.contentLength()
            var done = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                part.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct >= lastPct + 5) { lastPct = pct; withContext(Dispatchers.Main) { progress(pct) } }
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("Download was cut short")
        }
        out.delete()
        if (!part.renameTo(out)) throw IOException("Couldn't save the update")
        out
    }

    companion object {
        const val BASE = "https://raw.githubusercontent.com/matt159/surfwhack/main/apk"
    }
}
