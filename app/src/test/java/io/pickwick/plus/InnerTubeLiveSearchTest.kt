package io.pickwick.plus

import io.pickwick.plus.data.InnerTubeSearch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hits the real InnerTube endpoint once, to prove
 * [InnerTubeSearch.PARAMS_RECENT_VIDEOS_BY_DATE] still means "sorted by upload
 * date". Network-dependent by nature, so it is not part of the normal test run —
 * un-@Ignore it when the fresh pass goes quiet and you need to know whether the
 * endpoint, the params or the parser moved.
 */
class InnerTubeLiveSearchTest {

    @org.junit.Ignore("Live network call — run by hand when InnerTube behaviour is in doubt")
    @Test
    fun dateSortedSearchReturnsRecentVideosNewestFirst() = runBlocking {
        val videos = InnerTubeSearch().dateSortedVideos("woodworking")
        println("live InnerTube: ${videos?.size ?: "null"} videos")
        videos?.take(10)?.forEach {
            val ageHours = (System.currentTimeMillis() - it.publishedMs) / 3_600_000
            println("  ${ageHours}h  ${it.durationSeconds}s  ${it.channelName} — ${it.title}")
        }
        requireNotNull(videos) { "InnerTube returned nothing — see the log line above" }
        assertTrue(videos.isNotEmpty())
        // Date-sorted means the whole first page is fresh; relevance order would
        // be full of years-old classics.
        // The params constant's upload-date window is THIS_WEEK, so every result
        // on the page must be within a week (plus a day of slack for the
        // relative-time rounding "1 week ago" implies).
        val ages = videos.map { System.currentTimeMillis() - it.publishedMs }
        assertTrue("expected a fresh page, got ages=$ages", ages.all { it < 8 * 86_400_000L })
    }
}
