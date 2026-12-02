package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The last Discover answer per source list, so reopening Discover is instant
 * and free — the model is only called again on Regenerate. Holds the taste
 * profile, each pick's resolved video (or a recorded miss, so a pick YouTube
 * doesn't have isn't searched on every open), and the picks shown in earlier
 * rounds, which Regenerate sends back as "avoid".
 *
 * Per profile, like the board whose lists it is keyed by. A cache: losing it
 * costs one model call, so a malformed entry simply decodes to null.
 */
class DiscoverCacheStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "discover", profileId)

    fun load(sourceKey: String): Entry? =
        prefs.getString(KEY_PREFIX + sourceKey, null)?.let { decode(it) }

    fun save(sourceKey: String, entry: Entry) {
        prefs.edit().putString(KEY_PREFIX + sourceKey, encode(entry).toString()).apply()
    }

    fun delete(sourceKey: String) {
        prefs.edit().remove(KEY_PREFIX + sourceKey).apply()
    }

    data class Entry(
        val profile: TasteProfile,
        /** Pick key → its video; a key mapped to null was searched and not found. */
        val resolved: Map<String, Video?>,
        /** Picks from earlier rounds, newest last — Regenerate's avoid list. */
        val history: List<TastePick>,
        val createdMs: Long
    )

    companion object {
        private const val KEY_PREFIX = "src:"

        /** Bounded so a playlist regenerated fifty times doesn't grow a novel. */
        internal const val MAX_HISTORY = 120

        private fun encodePick(p: TastePick) = JSONObject().put("artist", p.artist).put("track", p.track)

        private fun decodePick(o: JSONObject?): TastePick? {
            o ?: return null
            val pick = TastePick(o.optString("artist"), o.optString("track"))
            return pick.takeIf { it.artist.isNotBlank() && it.track.isNotBlank() }
        }

        private fun decodePicks(a: JSONArray?): List<TastePick> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { decodePick(a.optJSONObject(it)) }

        internal fun encode(e: Entry): JSONObject = JSONObject()
            .put("createdMs", e.createdMs)
            .put("summary", e.profile.summary)
            .put("styles", JSONArray().apply {
                e.profile.styles.forEach { s ->
                    put(JSONObject()
                        .put("name", s.name)
                        .put("why", s.why)
                        .put("picks", JSONArray().apply { s.picks.forEach { put(encodePick(it)) } }))
                }
            })
            .put("resolved", JSONObject().apply {
                e.resolved.forEach { (k, v) -> put(k, v?.let { VideoJson.encode(it) } ?: JSONObject.NULL) }
            })
            .put("history", JSONArray().apply { e.history.takeLast(MAX_HISTORY).forEach { put(encodePick(it)) } })

        internal fun decode(json: String): Entry? = runCatching {
            val o = JSONObject(json)
            val stylesJson = o.optJSONArray("styles") ?: JSONArray()
            val styles = (0 until stylesJson.length()).mapNotNull { i ->
                val s = stylesJson.optJSONObject(i) ?: return@mapNotNull null
                TasteStyle(s.optString("name"), s.optString("why"), decodePicks(s.optJSONArray("picks")))
            }
            val resolvedJson = o.optJSONObject("resolved") ?: JSONObject()
            val resolved = resolvedJson.keys().asSequence().associateWith { k ->
                resolvedJson.optJSONObject(k)?.let { VideoJson.decode(it) }
            }
            Entry(
                profile = TasteProfile(o.optString("summary"), styles),
                resolved = resolved,
                history = decodePicks(o.optJSONArray("history")),
                createdMs = o.optLong("createdMs", 0)
            )
        }.getOrNull()
    }
}
