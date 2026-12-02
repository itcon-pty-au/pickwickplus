package io.pickwick.plus.data

import kotlin.math.ln
import kotlin.math.pow

/**
 * Topic shelf ordering: "the top content on the topic", not a chronological
 * firehose (user decision 2026-08-20). Popularity is log-scaled views —
 * linear views would let one viral video's channel-mates ride along and a
 * 10M-view outlier flatten everything else — decayed by age with a half-life,
 * so the card surfaces popular-and-current videos rather than a channel's
 * all-time back catalogue.
 *
 * Channel cards are untouched: a single channel's uploads stay date-sorted.
 */
object TopicRanking {

    /** Days for a video's score to halve. Tune by eye; 45 keeps a strong month-old video alive. */
    internal const val HALF_LIFE_DAYS = 45.0

    /**
     * Stand-in views when a source didn't carry a count (RSS omits the tag on
     * some entries, InnerTube on premieres). Small on the log scale — an
     * unknown ranks like a modest video instead of dropping to the floor or
     * jumping the queue.
     */
    internal const val UNKNOWN_VIEWS_PROXY = 1_000L

    private const val DAY_MS = 24 * 60 * 60 * 1000.0

    internal fun score(video: Video, nowMs: Long): Double {
        val views = if (video.viewCount >= 0) video.viewCount else UNKNOWN_VIEWS_PROXY
        val ageDays = if (video.publishedMs in 1..nowMs) {
            (nowMs - video.publishedMs) / DAY_MS
        } else {
            // Unknown upload time: assume one half-life old — neither buried
            // as ancient nor allowed to squat at the top as brand new.
            HALF_LIFE_DAYS
        }
        return ln(1.0 + views) * 0.5.pow(ageDays / HALF_LIFE_DAYS)
    }

    /**
     * The topic shelf: RSS/extractor shelf videos and fresh-pass hits in one
     * ranked list. First occurrence of an id wins, so pass the shelf first —
     * its metadata is the richer of the two when both saw the video.
     */
    fun rank(shelf: List<Video>, fresh: List<Video>, nowMs: Long = System.currentTimeMillis()): List<Video> =
        (shelf + fresh)
            .distinctBy { it.id }
            .sortedByDescending { score(it, nowMs) }
}
