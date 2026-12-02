package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray

/**
 * Videos of user-built list cards ([Card.TYPE_LIST]): a named, hand-curated
 * folder — "add this video to Road Trip" — with no feed behind it. The card on
 * the board carries the name and position; this store carries the videos,
 * keyed by the card's id. Append order is the list order (build top to
 * bottom, like a playlist).
 *
 * Same JSON-in-prefs pattern and commit() reasoning as [WatchLaterStore]:
 * user-curated data a refetch cannot rebuild.
 */
class CustomListStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "custom_lists", profileId)

    fun load(cardId: String): List<Video> =
        decode(prefs.getString(key(cardId), null).orEmpty())

    // add/remove are read-modify-write, and this store has two independent
    // writers (BoardViewModel on its lanes, CarService's toggle on IO) — the
    // process-global lock makes each mutation atomic so a simultaneous phone
    // edit and car toggle can't drop each other's write.
    fun add(cardId: String, video: Video): List<Video> = synchronized(WRITE_LOCK) {
        added(load(cardId), video).also { save(cardId, it) }
    }

    fun remove(cardId: String, videoId: String): List<Video> = synchronized(WRITE_LOCK) {
        load(cardId).filterNot { it.id == videoId }.also { save(cardId, it) }
    }

    /** Card removed from the board — its videos go with it. */
    fun delete(cardId: String) {
        synchronized(WRITE_LOCK) { prefs.edit().remove(key(cardId)).commit() }
    }

    /** Every list keyed by its card id — the export seam for [BoardConfig]. */
    internal fun exportAll(): Map<String, List<Video>> = prefs.all.keys
        .filter { it.startsWith(KEY_PREFIX) }
        .associate { it.removePrefix(KEY_PREFIX).let { id -> id to load(id) } }

    /**
     * Full replace for [BoardConfig.apply]: lists absent from the import are
     * removed, because their cards are gone from the imported board too and
     * an orphaned list would only leak. One commit under the write lock so a
     * concurrent car toggle can't interleave with a half-applied import.
     */
    internal fun importAll(lists: Map<String, List<Video>>) {
        synchronized(WRITE_LOCK) {
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith(KEY_PREFIX) }.forEach { editor.remove(it) }
            lists.forEach { (cardId, videos) ->
                editor.putString(key(cardId), VideoJson.encodeList(videos).toString())
            }
            editor.commit()
        }
    }

    private fun save(cardId: String, videos: List<Video>) {
        prefs.edit().putString(key(cardId), VideoJson.encodeList(videos).toString()).commit()
    }

    companion object {
        /** Process-global: instances exist per component (see BoardStore). */
        private val WRITE_LOCK = Any()

        private const val KEY_PREFIX = "list:"

        private fun key(cardId: String) = KEY_PREFIX + cardId

        /** Appends at the end; re-adding an existing video is a no-op (the
         *  list keeps its curated order rather than bumping the duplicate). */
        internal fun added(current: List<Video>, video: Video): List<Video> =
            if (current.any { it.id == video.id }) current else current + video

        internal fun decode(json: String): List<Video> = VideoJson.decodeList(json)
    }
}
