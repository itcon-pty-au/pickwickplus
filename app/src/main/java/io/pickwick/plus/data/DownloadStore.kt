package io.pickwick.plus.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * The download catalog: which videos live on disk, where, and in what state.
 * Same JSON-in-prefs pattern as [BoardStore]/[ShelfCacheStore]; the media bytes
 * themselves live under `filesDir/downloads/<videoId>/` ([dirFor]).
 *
 * Everything here is local — the catalog must render (and play) with no
 * network at all, which is the whole point of a download.
 */
class DownloadStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext
        .getSharedPreferences("downloads", Context.MODE_PRIVATE)

    /** One catalog entry. [video] keeps the shelf metadata so the catalog cell
     *  can render exactly like a board cell, offline. */
    data class Entry(
        val video: Video,
        val status: String,
        val savedAtMs: Long,
        val totalBytes: Long,
        /** True when a separate audio file was downloaded (HD split streams). */
        val hasAudio: Boolean,
        /** Why the last attempt failed — shown on the catalog row so a failure
         *  is diagnosable from the phone, without adb. Null unless FAILED. */
        val error: String? = null,
        /**
         * The chosen streams' content lengths (`clen`), recorded when the
         * first attempt resolves; -1 while unknown. The encode fingerprint for
         * resume: a retry re-resolves (URLs expire), and only a fresh URL with
         * the *same* clen serves the same bytes — the .part may append then.
         * A different clen (extractor client fallback under timeouts, an
         * upstream re-encode) means that file restarts rather than appending
         * foreign bytes.
         */
        val videoClen: Long = -1,
        val audioClen: Long = -1,
        /** Automatic (connectivity-return) retries consumed; a manual
         *  Download/Resume tap resets it. Caps runaway auto-retry loops. */
        val autoRetries: Int = 0,
        /**
         * Only the audio stream is saved (no video file) — the "music for the
         * car" choice, a fraction of the size. Falls back to a full download
         * for the rare video with no separate audio stream.
         */
        val audioOnly: Boolean = false
    ) {
        val isDone: Boolean get() = status == STATUS_DONE
    }

    /** Directory holding this video's files. Not created here. */
    fun dirFor(videoId: String): File =
        File(File(appContext.filesDir, ROOT_DIR), videoId)

    fun videoFile(videoId: String): File = File(dirFor(videoId), VIDEO_FILE)
    fun audioFile(videoId: String): File = File(dirFor(videoId), AUDIO_FILE)
    fun thumbFile(videoId: String): File = File(dirFor(videoId), THUMB_FILE)

    fun get(videoId: String): Entry? =
        decode(prefs.getString(KEY_PREFIX + videoId, null).orEmpty())

    /** Newest first — the catalog reads like "what did I just save". */
    fun all(): List<Entry> =
        prefs.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .mapNotNull { decode(prefs.getString(it, null).orEmpty()) }
            .sortedByDescending { it.savedAtMs }

    fun save(entry: Entry) {
        // commit(), not apply(): unlike a shelf cache, a lost write here
        // orphans real files on disk (bytes with no catalog entry to delete
        // them by) or strands a "downloading" entry forever.
        prefs.edit().putString(KEY_PREFIX + entry.video.id, encode(entry)).commit()
    }

    /** Removes the entry and every file behind it. */
    fun delete(videoId: String) {
        prefs.edit().remove(KEY_PREFIX + videoId).commit()
        dirFor(videoId).deleteRecursively()
    }

    /**
     * Bytes on disk under the downloads root (including partial files), plus
     * the device's free space. Walks the directory tree — call off-main.
     */
    fun diskUsage(): Pair<Long, Long> {
        val root = File(appContext.filesDir, ROOT_DIR)
        val used = if (root.exists()) {
            root.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        } else 0L
        return used to appContext.filesDir.usableSpace
    }

    /**
     * Local playback for a finished download, or null. Existence-checked: a
     * catalog entry whose files were cleared (storage settings, a failed
     * delete) must fall back to the network path instead of erroring.
     */
    fun localPlayback(videoId: String): YouTubeRepository.Playback? {
        val entry = get(videoId)?.takeIf { it.isDone } ?: return null
        if (entry.audioOnly) {
            // The audio file stands in as the sole (progressive) source: the
            // car takes audioUrl ?: videoUrl, the phone player plays it as a
            // picture-less file.
            val audio = audioFile(videoId).takeIf { it.length() > 0 } ?: return null
            return YouTubeRepository.Playback(
                title = entry.video.title,
                videoUrl = android.net.Uri.fromFile(audio).toString(),
                audioUrl = null
            )
        }
        val video = videoFile(videoId).takeIf { it.length() > 0 } ?: return null
        val audio = audioFile(videoId).takeIf { entry.hasAudio && it.length() > 0 }
        if (entry.hasAudio && audio == null) return null
        return YouTubeRepository.Playback(
            title = entry.video.title,
            videoUrl = android.net.Uri.fromFile(video).toString(),
            audioUrl = audio?.let { android.net.Uri.fromFile(it).toString() }
        )
    }

    companion object {
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"

        private const val ROOT_DIR = "downloads"
        private const val VIDEO_FILE = "video.mp4"
        private const val AUDIO_FILE = "audio.m4a"
        private const val THUMB_FILE = "thumb.jpg"
        private const val KEY_PREFIX = "dl:"

        internal fun encode(entry: Entry): String =
            JSONObject()
                .put("status", entry.status)
                .put("savedAt", entry.savedAtMs)
                .put("totalBytes", entry.totalBytes)
                .put("hasAudio", entry.hasAudio)
                .put("error", entry.error)
                .put("videoClen", entry.videoClen)
                .put("audioClen", entry.audioClen)
                .put("autoRetries", entry.autoRetries)
                .put("audioOnly", entry.audioOnly)
                .put("id", entry.video.id)
                .put("url", entry.video.url)
                .put("title", entry.video.title)
                .put("channelName", entry.video.channelName)
                .put("channelId", entry.video.channelId)
                .put("channelUrl", entry.video.channelUrl)
                .put("durationSeconds", entry.video.durationSeconds)
                .put("publishedMs", entry.video.publishedMs)
                .put("thumbnailUrl", entry.video.thumbnailUrl)
                .put("viewCount", entry.video.viewCount)
                .toString()

        internal fun decode(json: String): Entry? {
            if (json.isBlank()) return null
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            val status = o.optString("status").takeIf { it.isNotBlank() } ?: return null
            return Entry(
                video = Video(
                    id = id,
                    url = o.optString("url"),
                    title = o.optString("title"),
                    channelName = o.optString("channelName"),
                    channelId = o.optString("channelId"),
                    channelUrl = o.optString("channelUrl").takeIf { it.isNotBlank() },
                    durationSeconds = o.optLong("durationSeconds", 0),
                    publishedMs = o.optLong("publishedMs", 0),
                    thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() },
                    viewCount = o.optLong("viewCount", -1)
                ),
                status = status,
                savedAtMs = o.optLong("savedAt", 0),
                totalBytes = o.optLong("totalBytes", 0),
                hasAudio = o.optBoolean("hasAudio", false),
                error = o.optString("error").takeIf { it.isNotBlank() },
                videoClen = o.optLong("videoClen", -1),
                audioClen = o.optLong("audioClen", -1),
                autoRetries = o.optInt("autoRetries", 0),
                audioOnly = o.optBoolean("audioOnly", false)
            )
        }
    }
}
