package io.pickwick.plus.data

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/** Shared by activity instances; SimpleCache must have just one owner per directory. */
@UnstableApi
internal object PlaybackCache {
    private const val MAX_BYTES = 256L * 1024 * 1024
    private var cache: SimpleCache? = null

    /** Call on IO: opening the cache index can touch disk. */
    @Synchronized
    fun factory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        val upstream = ChunkedStreamDataSource.Factory(DefaultDataSource.Factory(app))
        val cached = try {
            val shared = cache ?: SimpleCache(
                File(app.cacheDir, "playback-media"),
                LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                StandaloneDatabaseProvider(app)
            ).also { cache = it }
            CacheDataSource.Factory()
                .setCache(shared)
                // Cache original stream offsets, before range URLs are rewritten.
                // The default full-URI key keeps different audio/video formats apart.
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } catch (e: Exception) {
            android.util.Log.w("PickwickPlus", "Playback cache unavailable", e)
            upstream
        }
        // Local downloads and content URIs bypass the network cache entirely.
        return DefaultDataSource.Factory(app, cached)
    }
}
