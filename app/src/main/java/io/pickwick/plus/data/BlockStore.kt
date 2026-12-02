package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the user asked never to see again (TODO B.4): channels blocked outright
 * and single videos hidden. One store, consulted by every surface — shelves,
 * topic discovery, the search passes and open search — so a block made
 * anywhere holds everywhere.
 *
 * Channels are blocked by UC… id *and* by (lowercased) name: search results on
 * the extractor-fallback path can carry a handle-form uploader URL and no id,
 * and a block that such a result slips past isn't a block. Same JSON-in-prefs
 * pattern as [BoardStore]; export/import (build step 10) rides along free.
 */
data class Blocklist(
    val channelIds: Set<String> = emptySet(),
    val channelNames: Set<String> = emptySet(),
    val videoIds: Set<String> = emptySet()
) {
    fun isEmpty(): Boolean = channelIds.isEmpty() && channelNames.isEmpty() && videoIds.isEmpty()

    fun blocksChannel(channelId: String, channelName: String): Boolean =
        (channelId.isNotBlank() && channelId in channelIds) ||
            (channelName.isNotBlank() && channelName.lowercase() in channelNames)

    fun blocks(video: Video): Boolean =
        video.id in videoIds || blocksChannel(video.channelId, video.channelName)

    fun withBlockedChannel(channelId: String, channelName: String): Blocklist = copy(
        channelIds = if (channelId.isBlank()) channelIds else channelIds + channelId,
        channelNames = if (channelName.isBlank()) {
            channelNames
        } else {
            channelNames + channelName.lowercase()
        }
    )

    fun withHiddenVideo(videoId: String): Blocklist =
        if (videoId.isBlank()) this else copy(videoIds = videoIds + videoId)

    companion object {
        internal fun encode(blocklist: Blocklist): String = JSONObject()
            .put("channelIds", JSONArray(blocklist.channelIds.toList()))
            .put("channelNames", JSONArray(blocklist.channelNames.toList()))
            .put("videoIds", JSONArray(blocklist.videoIds.toList()))
            .toString()

        /** Never throws: an unparseable blocklist reads as empty, not a crash. */
        internal fun decode(json: String): Blocklist {
            if (json.isBlank()) return Blocklist()
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return Blocklist()
            fun strings(key: String): Set<String> {
                val array = root.optJSONArray(key) ?: return emptySet()
                return (0 until array.length())
                    .mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
                    .toSet()
            }
            return Blocklist(
                channelIds = strings("channelIds"),
                channelNames = strings("channelNames"),
                videoIds = strings("videoIds")
            )
        }
    }
}

class BlockStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "blocklist", profileId)

    fun load(): Blocklist = Blocklist.decode(prefs.getString(KEY, null).orEmpty())

    fun save(blocklist: Blocklist) {
        // commit(): a block is a deliberate user decision, like a board edit —
        // losing one to a force-kill means the blocked content comes back.
        prefs.edit().putString(KEY, Blocklist.encode(blocklist)).commit()
    }

    companion object {
        private const val KEY = "blocklist"
    }
}
