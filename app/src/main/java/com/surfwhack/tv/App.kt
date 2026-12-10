package com.surfwhack.tv

import android.app.Application
import android.content.ComponentCallbacks2
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.surfwhack.tv.data.FeedStore
import com.surfwhack.tv.data.Prefs
import com.surfwhack.tv.data.RedditApi
import com.surfwhack.tv.data.RedgifsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class App : Application(), ImageLoaderFactory {
    lateinit var prefs: Prefs; private set
    lateinit var http: OkHttpClient; private set
    lateinit var reddit: RedditApi; private set
    lateinit var redgifs: RedgifsApi; private set
    lateinit var feeds: FeedStore; private set
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .addInterceptor { chain ->
                val req = chain.request()
                val b = req.newBuilder()
                if (req.header("User-Agent") == null) b.header("User-Agent", USER_AGENT)
                // Answer Reddit's "are you over 18?" interstitial up front, like a browser that
                // already clicked "yes". Content filtering is still done by the in-app NSFW toggle.
                if (req.url.host == "reddit.com" || req.url.host.endsWith(".reddit.com")) b.header("Cookie", "over18=1")
                chain.proceed(b.build())
            }
            .build()
        reddit = RedditApi(http)
        redgifs = RedgifsApi(http)
        feeds = FeedStore(reddit, prefs, appScope)
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(http)
        // Fire TV sticks have little RAM: keep the memory cache modest and prefer 16-bit bitmaps.
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("img")).maxSizeBytes(200L * 1024 * 1024).build() }
        .allowRgb565(true)
        .crossfade(false)
        .respectCacheHeaders(false)
        .build()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            coil.Coil.imageLoader(this).memoryCache?.clear()
        }
    }

    companion object {
        const val USER_AGENT = "android:com.surfwhack.tv:v1.0 (tv media browser)"
        lateinit var instance: App; private set
    }
}
