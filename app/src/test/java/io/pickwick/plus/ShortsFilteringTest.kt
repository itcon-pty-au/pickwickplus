package io.pickwick.plus

import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.ShortsProbe
import io.pickwick.plus.data.Video
import io.pickwick.plus.ui.BoardViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shorts reaching a shelf was a live complaint, and the cause was an ordering
 * mistake rather than a missing rule — so the ordering itself is what gets
 * pinned here.
 */
class ShortsFilteringTest {

    private fun video(id: String, durationSeconds: Long) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = id,
        channelName = "Channel",
        channelId = "UC1",
        durationSeconds = durationSeconds,
        publishedMs = 1_700_000_000_000L,
        thumbnailUrl = null
    )

    @Test
    fun mergingBeforeFilteringIsWhatActuallyDropsAShort() {
        // The same video from both sources: RSS has no duration, the uploads
        // tab knows it is 45 seconds.
        val fromRss = video("short000000", durationSeconds = 0)
        val fromExtractor = video("short000000", durationSeconds = 45)
        val normal = video("normal00000", durationSeconds = 600)

        // The bug: filtering each list first drops the extractor's record — the
        // only one that proves it is a Short — and the RSS twin then survives
        // the union untouched.
        val buggy = BoardViewModel.merge(
            listOf(fromRss, normal).filter(JunkFilter::keepFeedVideo),
            listOf(fromExtractor, normal).filter(JunkFilter::keepFeedVideo)
        )
        assertTrue("regression guard: the Short came back at the merge", buggy.any { it.id == "short000000" })

        // The fix: merge first so the extractor's duration wins, then filter.
        val fixed = BoardViewModel.merge(listOf(fromRss, normal), listOf(fromExtractor, normal))
            .filter(JunkFilter::keepSettledVideo)
        assertEquals(listOf("normal00000"), fixed.map { it.id })
    }

    @Test
    fun settledRuleKeepsGenuinelyUnknownDurationsForTheProbeToJudge() {
        // A brand-new upload the uploads tab has not indexed yet must survive
        // the rule — deleting it outright is what the probe exists to avoid.
        val unknown = video("unknown0000", durationSeconds = 0)
        assertTrue(JunkFilter.keepSettledVideo(unknown))
    }

    @Test
    fun probeIsSkippedEntirelyWhenEveryDurationIsKnown() = runBlocking {
        // No network here by construction: nothing is duration-less, so the
        // probe must short-circuit rather than reach for YouTube.
        val videos = listOf(video("a0000000000", 600), video("b0000000000", 240))
        assertEquals(videos, ShortsProbe.withoutUnknownShorts(videos))
    }
}
