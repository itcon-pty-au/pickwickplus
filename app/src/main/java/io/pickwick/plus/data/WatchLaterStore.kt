package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray

/**
 * The Watch Later shelf: an ordered list of video snapshots the user set
 * aside, newest first. A full [Video] is stored (not just the id) because the
 * shelf must render — title, thumbnail, duration — without any network.
 *
 * Same JSON-in-prefs pattern as [BoardStore], and the same commit() reasoning:
 * this is user-curated data a refetch cannot rebuild, written rarely.
 */
class WatchLaterStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "watch_later", profileId)

    fun load(): List<Video> = decode(prefs.getString(KEY_VIDEOS, null).orEmpty())

    fun save(videos: List<Video>) {
        prefs.edit().putString(KEY_VIDEOS, VideoJson.encodeList(videos).toString()).commit()
    }

    companion object {
        private const val KEY_VIDEOS = "videos"

        /**
         * One definition of what the menu toggle does: present → removed,
         * absent → added at the front (the shelf reads newest-saved first).
         * Pure, so the ViewModel and the tests share it.
         */
        internal fun toggled(current: List<Video>, video: Video): List<Video> =
            if (current.any { it.id == video.id }) {
                current.filterNot { it.id == video.id }
            } else {
                listOf(video) + current
            }

        internal fun decode(json: String): List<Video> = VideoJson.decodeList(json)
    }
}
