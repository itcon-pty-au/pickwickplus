package io.pickwick.plus

import io.pickwick.plus.data.TopicRanking
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The topic shelf's ordering contract: top content by views with a recency
 * decay, not a chronological feed. These pin the properties that matter —
 * which of two videos wins — rather than exact scores, so the half-life can
 * be tuned without rewriting the suite.
 */
class TopicRankingTest {

    private val now = 1_700_000_000_000L
    private val day = 86_400_000L

    private fun video(
        id: String,
        views: Long,
        ageDays: Long,
        fromNewChannel: Boolean = false
    ) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = id,
        channelName = "c",
        channelId = "UC1",
        durationSeconds = 600,
        publishedMs = now - ageDays * day,
        thumbnailUrl = null,
        viewCount = views,
        fromNewChannel = fromNewChannel
    )

    @Test
    fun moreViewsAtEqualAgeRanksHigher() {
        val ranked = TopicRanking.rank(
            listOf(video("low00000000", 1_000, 3), video("high0000000", 500_000, 3)),
            emptyList(),
            now
        )
        assertEquals(listOf("high0000000", "low00000000"), ranked.map { it.id })
    }

    @Test
    fun recencyDecayLetsAFreshVideoBeatAnOldOneWithMoreViews() {
        // 10x the views but three half-lives older → the fresh video wins.
        val ranked = TopicRanking.rank(
            listOf(video("old00000000", 500_000, 135), video("new00000000", 50_000, 2)),
            emptyList(),
            now
        )
        assertEquals("new00000000", ranked.first().id)
    }

    @Test
    fun aBackCatalogueGiantStillOutranksAWeakFreshVideo() {
        // The decay softens old hits, it doesn't erase them: a month-old
        // million-view video beats yesterday's hundred-view one.
        val ranked = TopicRanking.rank(
            listOf(video("giant000000", 1_000_000, 30), video("tiny0000000", 100, 1)),
            emptyList(),
            now
        )
        assertEquals("giant000000", ranked.first().id)
    }

    @Test
    fun freshPassHitsCompeteInTheSameOrderNotAppended() {
        val shelf = listOf(video("shelf000000", 1_000, 2))
        val fresh = listOf(video("fresh000000", 900_000, 2, fromNewChannel = true))
        val ranked = TopicRanking.rank(shelf, fresh, now)
        assertEquals(listOf("fresh000000", "shelf000000"), ranked.map { it.id })
    }

    @Test
    fun duplicateIdsKeepTheShelfCopy() {
        val shelf = listOf(video("dup00000000", 5_000, 2))
        val fresh = listOf(video("dup00000000", 5_000, 2, fromNewChannel = true))
        val ranked = TopicRanking.rank(shelf, fresh, now)
        assertEquals(1, ranked.size)
        assertTrue(!ranked.single().fromNewChannel)
    }

    @Test
    fun unknownViewsRankLikeAModestVideoNotTheFloorOrTheTop() {
        val ranked = TopicRanking.rank(
            listOf(
                video("unknown0000", -1, 2),
                video("popular0000", 1_000_000, 2),
                video("zero0000000", 0, 2)
            ),
            emptyList(),
            now
        )
        assertEquals(listOf("popular0000", "unknown0000", "zero0000000"), ranked.map { it.id })
    }

    @Test
    fun unknownUploadTimeIsNeitherBuriedNorPinnedToTheTop() {
        val undated = video("undated0000", 10_000, 0).copy(publishedMs = 0L)
        val fresh = video("fresh000000", 10_000, 1)
        val ancient = video("ancient0000", 10_000, 400)
        val ranked = TopicRanking.rank(listOf(undated, fresh, ancient), emptyList(), now)
        assertEquals(listOf("fresh000000", "undated0000", "ancient0000"), ranked.map { it.id })
    }
}
