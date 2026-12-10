package com.surfwhack.tv.data

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Downloads the first couple of MB of upcoming clips into the shared media cache, so the
 * player can start them instantly. Only one preload runs at a time; a new request cancels
 * the old one. Uses no decoder, just the network.
 */
@OptIn(UnstableApi::class)
class VideoPreloader(private val factory: CacheDataSource.Factory, private val scope: CoroutineScope) {
    private var job: Job? = null
    @Volatile private var writer: CacheWriter? = null

    fun preload(urls: List<String>) {
        cancel()
        if (urls.isEmpty()) return
        job = scope.launch(Dispatchers.IO) {
            for (url in urls) {
                if (!isActive) break
                val spec = DataSpec.Builder().setUri(url).setLength(PRELOAD_BYTES).build()
                val w = CacheWriter(factory.createDataSource(), spec, null, null)
                writer = w
                runCatching { w.cache() } // already cached → returns at once; errors don't matter
                writer = null
            }
        }
    }

    fun cancel() {
        writer?.cancel()
        job?.cancel()
        job = null
    }

    companion object {
        /** ~3–5 s of HD video: enough to start playing while the rest streams in. */
        private const val PRELOAD_BYTES = 2_500_000L
    }
}
