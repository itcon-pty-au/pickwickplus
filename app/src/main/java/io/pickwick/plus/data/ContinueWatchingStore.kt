package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray

/**
 * Video snapshots for the Continue Watching shelf. [WatchHistoryStore] knows
 * *where* the user is in a video but nothing about the video itself (no
 * title, no thumbnail) — so every play records a snapshot here, and the shelf
 * is the join: snapshots whose history entry says "started but not finished",
 * ordered by when they were last watched.
 *
 * Bounded at [MAX_ENTRIES], most-recently-played first. apply(), not
 * commit(): a snapshot is re-recorded on the next play of the same video, so
 * losing one to a force-kill costs a shelf entry, not user-curated data.
 */
class ContinueWatchingStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "continue_watching", profileId)

    fun all(): List<Video> = decode(prefs.getString(KEY_VIDEOS, null).orEmpty())

    // Mutations are read-modify-write with three independent writer paths
    // (phone play, external-link play, and the car's track transitions) —
    // the process-global lock keeps a simultaneous phone play and car
    // auto-advance from silently dropping each other's snapshot, and a
    // just-removed entry from being resurrected by a concurrent record.

    /** Records a play: [video] moves to (or enters at) the front. */
    fun record(video: Video) = synchronized(WRITE_LOCK) {
        save(recorded(all(), video))
    }

    /**
     * Records a play only when no snapshot for the id exists yet — the
     * external-link path, whose minimal metadata must not overwrite a richer
     * snapshot a board or search play already saved.
     */
    fun recordIfAbsent(video: Video) = synchronized(WRITE_LOCK) {
        val current = all()
        if (current.none { it.id == video.id }) save(recorded(current, video))
    }

    /** The shelf's "remove" action; also drops the id from future joins. */
    fun remove(videoId: String) = synchronized(WRITE_LOCK) {
        save(all().filterNot { it.id == videoId })
    }

    private fun save(videos: List<Video>) {
        prefs.edit().putString(KEY_VIDEOS, VideoJson.encodeList(videos).toString()).apply()
    }

    companion object {
        /** Process-global: instances exist per component (see BoardStore). */
        private val WRITE_LOCK = Any()

        /** Recording bound — history joins cut the shelf far below this. */
        internal const val MAX_ENTRIES = 50

        /** How many rows the shelf shows at most. */
        internal const val SHELF_LIMIT = 15

        private const val KEY_VIDEOS = "videos"

        /** Dedupe by id, newest play first, bounded. Pure for the tests. */
        internal fun recorded(current: List<Video>, video: Video): List<Video> =
            (listOf(video) + current.filterNot { it.id == video.id })
                .take(MAX_ENTRIES)

        /**
         * The shelf itself: snapshots that are genuinely mid-watch — started
         * (>1%, so an accidental tap doesn't pin a video here) and not
         * finished (a finished video's place is the watched dimming on its
         * own shelf, not a resume row) — most recently watched first.
         */
        internal fun shelf(
            snapshots: List<Video>,
            progress: Map<String, WatchProgress>,
            limit: Int = SHELF_LIMIT
        ): List<Video> = snapshots
            .mapNotNull { video ->
                val p = progress[video.id] ?: return@mapNotNull null
                if (p.isFinished || p.fraction <= 0.01f) return@mapNotNull null
                video to p.lastWatchedAt
            }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }

        internal fun decode(json: String): List<Video> = VideoJson.decodeList(json)
    }
}
