package com.surfwhack.tv

import android.app.Application
import android.content.ComponentCallbacks2
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import android.os.Build
import coil.disk.DiskCache
import coil.memory.MemoryCache
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.surfwhack.tv.data.FeedStore
import com.surfwhack.tv.data.FourChanApi
import com.surfwhack.tv.data.ProviderLock
import com.surfwhack.tv.data.Providers
import com.surfwhack.tv.data.ExtensionStore
import com.surfwhack.tv.data.MediaHeaders
import com.surfwhack.tv.ui.WebViewRenderer
import com.surfwhack.tv.data.RedditApi
import com.surfwhack.tv.data.RedditProvider
import com.surfwhack.tv.data.RedgifsProvider
import com.surfwhack.tv.data.FourChanProvider
import com.surfwhack.tv.data.Updater
import com.surfwhack.tv.data.History
import com.surfwhack.tv.data.VideoPreloader
import com.surfwhack.tv.data.Prefs
import com.surfwhack.tv.data.RedgifsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class App : Application(), ImageLoaderFactory {
    lateinit var prefs: Prefs; private set
    lateinit var http: OkHttpClient; private set
    lateinit var redgifs: RedgifsApi; private set
    lateinit var feeds: FeedStore; private set
    lateinit var providers: Providers; private set
    lateinit var providerLock: ProviderLock; private set
    lateinit var extensions: ExtensionStore; private set
    lateinit var history: History; private set

    /** Recently played video, kept on disk so ▲ / rewatching doesn't download again. */
    val mediaCache: SimpleCache by lazy {
        SimpleCache(cacheDir.resolve("media"), LeastRecentlyUsedCacheEvictor(MEDIA_CACHE_BYTES), StandaloneDatabaseProvider(this))
    }

    /** Network-through-cache source used by the player and the preloader. */
    val mediaDataSource: CacheDataSource.Factory by lazy {
        CacheDataSource.Factory()
            .setCache(mediaCache)
            .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(http))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    val updater by lazy { Updater(this, http) }
    val preloader by lazy { VideoPreloader(mediaDataSource, appScope) }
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
                chain.proceed(b.build())
            }
            // Referer and the like for media hosts that need them (extensions' "mediaHeaders").
            .addInterceptor(MediaHeaders.interceptor)
            .build()
        redgifs = RedgifsApi(http)
        history = History(filesDir, appScope)
        // Every source, in Source-switcher order. Add new ones (see ExternalProvider.kt) here.
        providers = Providers(
            listOf(
                RedgifsProvider(redgifs),
                FourChanProvider(FourChanApi(http)),
                RedditProvider(RedditApi(http, redgifs)),
            )
        )
        // Installed extensions become sources too (and register their ids before saved data is read).
        extensions = ExtensionStore(this, http).also {
            it.renderer = WebViewRenderer(this)
            it.loadInstalled(providers)
        }
        providerLock = ProviderLock(prefs)
        feeds = FeedStore(providers, providerLock, prefs, history, appScope)
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(http)
        // Fire TV sticks have little RAM: keep the memory cache modest and prefer 16-bit bitmaps.
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("img")).maxSizeBytes(200L * 1024 * 1024).build() }
        .allowRgb565(true)
        .crossfade(false)
        .respectCacheHeaders(false)
        // Animated GIFs (4chan): the platform decoder on Android 9+, Coil's own before that.
        .components { if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory()) else add(GifDecoder.Factory()) }
        .build()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            coil.Coil.imageLoader(this).memoryCache?.clear()
        }
    }

    companion object {
        private const val MEDIA_CACHE_BYTES = 300L * 1024 * 1024
        const val USER_AGENT = "android:com.surfwhack.tv:v1.0 (tv media browser)"
        lateinit var instance: App; private set
    }
}
