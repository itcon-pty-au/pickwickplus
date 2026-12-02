package io.pickwick.plus.data

import android.content.Context
import org.json.JSONObject

/**
 * Per-card shelf persistence, so an app open paints every card instantly from
 * its last known shelf instead of refetching the world (RSS is cheap, but the
 * search passes a topic card now runs are not). Same JSON-in-prefs pattern as
 * [BoardStore] and the same reasoning: export is a file copy, new [Video]
 * fields decode as defaults, and a parse failure degrades to "no cache".
 *
 * Freshness contract (TODO B.2): younger than [TTL_MS] the cache *is* the
 * shelf — no network at all on open; older, it still paints first but a
 * background revalidation replaces it. A user-initiated Refresh always
 * bypasses this store.
 */
class ShelfCacheStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "shelf_cache", profileId)

    data class CachedShelf(val videos: List<Video>, val savedAtMs: Long) {
        fun isFresh(nowMs: Long): Boolean = nowMs - savedAtMs < TTL_MS
    }

    fun load(cardId: String): CachedShelf? =
        decode(prefs.getString(KEY_PREFIX + cardId, null).orEmpty())

    fun save(cardId: String, videos: List<Video>, nowMs: Long = System.currentTimeMillis()) {
        // apply(), not commit(): a shelf cache is recomputable, so losing a
        // write to a force-kill costs one refetch — not worth an fsync on the
        // path that runs after every card load.
        prefs.edit().putString(KEY_PREFIX + cardId, encode(videos, nowMs)).apply()
    }

    fun remove(cardId: String) {
        prefs.edit().remove(KEY_PREFIX + cardId).apply()
    }

    companion object {
        /** A day: card content churns slowly, and every card has manual Refresh. */
        const val TTL_MS = 24L * 60 * 60 * 1000

        private const val KEY_PREFIX = "shelf:"

        internal fun encode(videos: List<Video>, savedAtMs: Long): String =
            JSONObject()
                .put("savedAt", savedAtMs)
                .put("videos", VideoJson.encodeList(videos))
                .toString()

        internal fun decode(json: String): CachedShelf? {
            if (json.isBlank()) return null
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val savedAt = root.optLong("savedAt", -1L)
            if (savedAt <= 0) return null
            val array = root.optJSONArray("videos") ?: return null
            return CachedShelf(VideoJson.decodeList(array), savedAt)
        }
    }
}
