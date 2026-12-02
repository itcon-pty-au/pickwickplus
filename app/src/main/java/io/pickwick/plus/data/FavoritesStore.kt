package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray

/**
 * The Favorites shelf: videos (typically songs) the user wants at hand
 * permanently — unlike Watch Later, playing one through is not a reason for
 * it to leave. Newest-favorited first; in the car this is a top-level tab.
 *
 * Same JSON-in-prefs pattern and commit() reasoning as [WatchLaterStore]:
 * user-curated data a refetch cannot rebuild, written rarely.
 */
class FavoritesStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "favorites", profileId)

    fun load(): List<Video> = decode(prefs.getString(KEY_VIDEOS, null).orEmpty())

    fun save(videos: List<Video>) {
        prefs.edit().putString(KEY_VIDEOS, VideoJson.encodeList(videos).toString()).commit()
    }

    companion object {
        private const val KEY_VIDEOS = "videos"

        /** Identical toggle semantics to Watch Later — one shared definition. */
        internal fun toggled(current: List<Video>, video: Video): List<Video> =
            WatchLaterStore.toggled(current, video)

        internal fun decode(json: String): List<Video> = VideoJson.decodeList(json)
    }
}
