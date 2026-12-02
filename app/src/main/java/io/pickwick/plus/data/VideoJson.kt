package io.pickwick.plus.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * The one JSON shape a persisted [Video] has, shared by every store that
 * saves video snapshots (shelf cache, watch later, continue watching) — so
 * an export stays one consistent format and a new [Video] field is added in
 * exactly one place. Same contract as the rest of the prefs stores: absent
 * keys decode to defaults, and a malformed entry decodes to null rather
 * than throwing.
 */
internal object VideoJson {

    fun encode(v: Video): JSONObject = JSONObject()
        .put("id", v.id)
        .put("url", v.url)
        .put("title", v.title)
        .put("channelName", v.channelName)
        .put("channelId", v.channelId)
        .put("channelUrl", v.channelUrl)
        .put("durationSeconds", v.durationSeconds)
        .put("publishedMs", v.publishedMs)
        .put("thumbnailUrl", v.thumbnailUrl)
        .put("viewCount", v.viewCount)
        .put("fromNewChannel", v.fromNewChannel)

    fun decode(o: JSONObject): Video? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        return Video(
            id = id,
            url = o.optString("url"),
            title = o.optString("title"),
            channelName = o.optString("channelName"),
            channelId = o.optString("channelId"),
            channelUrl = o.optString("channelUrl").takeIf { it.isNotBlank() },
            durationSeconds = o.optLong("durationSeconds", 0),
            publishedMs = o.optLong("publishedMs", 0),
            thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() },
            viewCount = o.optLong("viewCount", -1),
            fromNewChannel = o.optBoolean("fromNewChannel", false)
        )
    }

    fun encodeList(videos: List<Video>): JSONArray =
        JSONArray().also { array -> videos.forEach { array.put(encode(it)) } }

    fun decodeList(array: JSONArray): List<Video> =
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { decode(it) }
        }

    /**
     * The raw-prefs-string form every video-list store needs: blank or
     * malformed JSON decodes to an empty list rather than throwing. One
     * definition — this was copy-pasted into four store companions before.
     */
    fun decodeList(json: String): List<Video> {
        if (json.isBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return decodeList(array)
    }
}
