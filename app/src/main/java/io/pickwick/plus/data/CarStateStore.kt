package io.pickwick.plus.data

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray

/**
 * The car session's durable state, so a new drive starts where the last one
 * ended: playback settings (shuffle / repeat / speed — previously reset on
 * every service start) and the last-played queue with its current track.
 *
 * Order and cursor share one JSON snapshot. Periodic checkpoints use apply();
 * explicit mode changes and parking commit the complete snapshot durably.
 */
class CarStateStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("car_state", Context.MODE_PRIVATE)

    /** ExoPlayer's shuffleModeEnabled, verbatim. */
    var shuffle: Boolean
        get() = prefs.getBoolean(KEY_SHUFFLE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHUFFLE, value).apply()
        }

    /** A [androidx.media3.common.Player] repeat-mode constant (0/1/2). */
    var repeatMode: Int
        get() = prefs.getInt(KEY_REPEAT, 0)
        set(value) {
            prefs.edit().putInt(KEY_REPEAT, value).apply()
        }

    var speed: Float
        get() = prefs.getFloat(KEY_SPEED, 1f)
        set(value) {
            prefs.edit().putFloat(KEY_SPEED, value).apply()
        }

    /** The id of the track the car last played, updated on every transition. */
    var currentVideoId: String?
        get() = prefs.getString(KEY_CURRENT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_CURRENT, value).apply()
        }

    /**
     * The last queue the car played: the folder's videos in served order plus
     * the browse parent they came from (so a restored queue keeps the same
     * folder identity a live one carries in its media ids).
     */
    fun saveQueue(parentId: String?, videos: List<Video>) {
        prefs.edit()
            .putString(KEY_QUEUE, encodeQueue(parentId, videos).toString())
            .apply()
    }

    fun loadQueue(): SavedQueue? =
        decodeQueue(prefs.getString(KEY_QUEUE, null).orEmpty())
            ?.let { if (it.positionMs != null) it else it.copy(currentVideoId = currentVideoId) }

    /** One transaction: order, cursor and modes always describe the same cycle. */
    fun saveSession(queue: SavedQueue, shuffle: Boolean, repeatMode: Int, sync: Boolean = false) {
        val json = encodeSession(queue)
        val edit = prefs.edit().putString(KEY_QUEUE, json.toString())
            .putString(KEY_CURRENT, queue.currentVideoId)
            .putBoolean(KEY_SHUFFLE, shuffle).putInt(KEY_REPEAT, repeatMode)
        if (sync) edit.commit() else edit.apply()
    }

    data class SavedQueue(
        val parentId: String?,
        val videos: List<Video>,
        val currentVideoId: String? = null,
        val positionMs: Long? = null,
        val cycle: CarShuffleCycle = CarShuffleCycle(emptyList())
    )

    companion object {
        internal fun encodeSession(queue: SavedQueue): JSONObject =
            encodeQueue(queue.parentId, queue.videos)
                .put("currentVideoId", queue.currentVideoId ?: JSONObject.NULL)
                .put("positionMs", queue.positionMs ?: 0L)
                .put("shuffleOrder", JSONArray(queue.cycle.order))
                .put("nextShuffleOrder", JSONArray(queue.cycle.next))

        private const val KEY_SHUFFLE = "shuffle"
        private const val KEY_REPEAT = "repeat"
        private const val KEY_SPEED = "speed"
        private const val KEY_CURRENT = "current_video_id"
        private const val KEY_QUEUE = "queue"

        internal fun encodeQueue(parentId: String?, videos: List<Video>): JSONObject =
            JSONObject()
                .put("parentId", parentId ?: JSONObject.NULL)
                .put("videos", VideoJson.encodeList(videos))

        /** Blank/corrupt/empty decodes to null — "nothing to restore". */
        internal fun decodeQueue(json: String): SavedQueue? {
            if (json.isBlank()) return null
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val videos = o.optJSONArray("videos")
                ?.let { VideoJson.decodeList(it) }.orEmpty()
            if (videos.isEmpty()) return null
            return SavedQueue(
                parentId = if (o.isNull("parentId")) null else o.optString("parentId").takeIf { it.isNotBlank() },
                videos = videos,
                currentVideoId = if (o.isNull("currentVideoId")) null else o.optString("currentVideoId").takeIf { it.isNotBlank() },
                positionMs = if (o.has("positionMs")) o.optLong("positionMs").coerceAtLeast(0) else null,
                cycle = CarShuffleCycle(readIds(o, "shuffleOrder"), readIds(o, "nextShuffleOrder"))
            )
        }

        private fun readIds(o: JSONObject, key: String): List<String> {
            val array = o.optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.distinct()
        }
    }
}
