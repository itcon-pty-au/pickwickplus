package io.pickwick.plus.data

import android.content.Context

@androidx.compose.runtime.Immutable
data class WatchProgress(
    val positionMs: Long,
    val durationMs: Long,
    val lastWatchedAt: Long = 0L
) {
    val fraction: Float
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /**
     * Finished means actually reached the end (STATE_ENDED saves 100%), with a
     * small 2% grace for backing out during the credits. Deliberately strict: a
     * video abandoned at 91% must stay resumable.
     */
    val isFinished: Boolean get() = fraction >= 0.98f

    companion object {
        internal fun encode(p: WatchProgress) =
            "${p.positionMs}|${p.durationMs}|${p.lastWatchedAt}"

        /** Tolerates the two-field form; anything else is treated as no history. */
        internal fun decode(raw: String): WatchProgress? {
            val parts = raw.split('|')
            if (parts.size < 2) return null
            val pos = parts[0].toLongOrNull() ?: return null
            val dur = parts[1].toLongOrNull() ?: return null
            return WatchProgress(pos, dur, parts.getOrNull(2)?.toLongOrNull() ?: 0L)
        }
    }
}

/**
 * Local, on-device watch history, keyed by video id (see [watchKey]). Single
 * user, no accounts, no cloud — Pickwick's per-profile suffix and cross-device
 * merge are both deliberately dropped (v1 is one board, one person).
 */
class WatchHistoryStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "watch_history", profileId)

    fun progress(videoUrl: String): WatchProgress? =
        prefs.getString(watchKey(videoUrl), null)?.let { WatchProgress.decode(it) }

    /**
     * [sync] = commit() (default): a force-kill (deploy, crash, power cut)
     * drops apply()'s pending async write and the in-progress video would
     * lose its place — synchronous write bounds the loss to one tick. But
     * commit() rewrites the whole prefs file, so high-frequency periodic
     * savers (the car's 5s ticker) pass sync = false and reserve the
     * synchronous write for their stop points (pause, destroy), which gives
     * the same worst-case guarantee for a fraction of the fsyncs.
     */
    fun save(videoUrl: String, positionMs: Long, durationMs: Long, sync: Boolean = true) {
        if (durationMs <= 0) return
        val edit = prefs.edit()
            .putString(
                watchKey(videoUrl),
                WatchProgress.encode(
                    WatchProgress(positionMs, durationMs, System.currentTimeMillis())
                )
            )
        if (sync) edit.commit() else edit.apply()
    }

    /** Whole store in one read — the board needs every shelf's marks at once. */
    fun all(): Map<String, WatchProgress> =
        prefs.all.mapNotNull { (key, raw) ->
            (raw as? String)?.let { WatchProgress.decode(it) }?.let { key to it }
        }.toMap()

    companion object {
        private val WATCH_VIDEO_ID = Regex("[?&]v=([A-Za-z0-9_-]{11})")

        /**
         * Video id when [url] carries one, the full URL otherwise — a fresh
         * store, so rekeying by id (rather than the page URL) needs no
         * migration. Ids are stable across a channel's RSS-vs-extractor
         * representations of the same video; URLs aren't guaranteed to be.
         */
        internal fun watchKey(url: String): String =
            WATCH_VIDEO_ID.find(url)?.groupValues?.get(1) ?: url
    }
}
