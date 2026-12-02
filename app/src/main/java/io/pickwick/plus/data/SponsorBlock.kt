package io.pickwick.plus.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray

/**
 * SponsorBlock (sponsor.ajay.app): crowd-sourced markers for the advertising
 * baked into the footage itself — sponsor reads, merch plugs, intros/outros,
 * "like and subscribe" pleas. YouTube's own ad breaks never reach us (the
 * extractor pulls raw streams), so these segments are the only ads left.
 *
 * Privacy: lookups use the hash-prefix endpoint. The server sees only the
 * first 4 hex chars of sha256(videoId) and answers with every video matching
 * that prefix, so it cannot tell which one is actually being watched.
 */
object SponsorBlock {

    data class Segment(val startMs: Long, val endMs: Long)

    private const val API = "https://sponsor.ajay.app/api/skipSegments"

    /**
     * Everything promotional, plus intros/outros. A named constant because the
     * plan makes this user-configurable later — the wiring then reads a
     * setting and passes it in; nothing else about the lookup changes.
     */
    val CATEGORIES =
        listOf("sponsor", "selfpromo", "intro", "outro", "interaction")

    private val VIDEO_ID = Regex("[?&]v=([A-Za-z0-9_-]{11})")
    private val BARE_ID = Regex("^[A-Za-z0-9_-]{11}$")

    /**
     * Tail guard: landing exactly on endMs must not re-match on the next tick
     * while the seek is still settling. Mirrors PlayerActivity's poll cadence.
     */
    private const val TAIL_GUARD_MS = 300L

    /** Watch-page or youtu.be URL → video id; null for local/sideloaded URIs. */
    fun videoIdOf(pageUrl: String): String? =
        VIDEO_ID.find(pageUrl)?.groupValues?.get(1)
            ?: pageUrl.substringAfterLast("youtu.be/", "").substringBefore('?')
                .takeIf { BARE_ID.matches(it) }

    /**
     * The segment (if any) the current position sits inside and should be
     * skipped past. Pure so the poll loop's logic is testable without a
     * player: the tail guard means a position exactly at endMs (or within
     * 300ms of it) never re-matches while a seek there is still settling.
     */
    fun segmentToSkip(posMs: Long, segments: List<Segment>): Segment? =
        segments.firstOrNull { posMs >= it.startMs && posMs < it.endMs - TAIL_GUARD_MS }

    /** The hash-prefix lookup URL for a video id and category set. */
    fun lookupUrl(videoId: String, categories: List<String>): String {
        val prefix = java.security.MessageDigest.getInstance("SHA-256")
            .digest(videoId.toByteArray(Charsets.UTF_8))
            .take(2)
            .joinToString("") { "%02x".format(it) }
        return "$API/$prefix".toHttpUrl().newBuilder()
            .addQueryParameter(
                "categories",
                categories.joinToString(",", "[", "]") { "\"$it\"" }
            )
            .build()
            .toString()
    }

    /**
     * Marked segments for one video, merged and sorted. Empty on any failure —
     * playback must never wait on or break over this. Blocking; call on IO.
     */
    fun segmentsFor(
        videoId: String,
        categories: List<String> = CATEGORIES
    ): List<Segment> = runCatching {
        val url = lookupUrl(videoId, categories)
        val body = Http.client.newCall(Request.Builder().url(url).build())
            .execute().use { resp ->
                // 404 is the API's "no segments known", not an error.
                if (!resp.isSuccessful) return@runCatching emptyList()
                resp.body?.string().orEmpty()
            }
        parse(body, videoId)
    }.getOrDefault(emptyList())

    /** Response body → merged segments; pure so the JVM tests can reach it. */
    internal fun parse(body: String, videoId: String): List<Segment> = runCatching {
        val matches = JSONArray(body)
        val raw = mutableListOf<Segment>()
        for (i in 0 until matches.length()) {
            val video = matches.getJSONObject(i)
            // The hash-prefix endpoint answers with every video sharing the
            // prefix; only this one's segments apply.
            if (video.optString("videoID") != videoId) continue
            val segments = video.optJSONArray("segments") ?: continue
            for (j in 0 until segments.length()) {
                val s = segments.getJSONObject(j)
                // Other action types (mute, full-video label, chapters) are not
                // stretches of footage to jump over.
                if (s.optString("actionType", "skip") != "skip") continue
                val times = s.optJSONArray("segment") ?: continue
                val startMs = (times.getDouble(0) * 1000).toLong()
                val endMs = (times.getDouble(1) * 1000).toLong()
                // Sub-second marks aren't worth a visible seek hiccup.
                if (endMs - startMs >= 1000) raw += Segment(startMs, endMs)
            }
        }
        merge(raw)
    }.getOrDefault(emptyList())

    /**
     * Overlapping/adjacent community marks become one stretch, so the skip
     * loop makes a single jump instead of chaining seeks through each.
     */
    private fun merge(segments: List<Segment>): List<Segment> {
        val sorted = segments.sortedBy { it.startMs }
        val out = mutableListOf<Segment>()
        for (s in sorted) {
            val last = out.lastOrNull()
            if (last != null && s.startMs <= last.endMs) {
                if (s.endMs > last.endMs) out[out.lastIndex] = last.copy(endMs = s.endMs)
            } else out += s
        }
        return out
    }
}
