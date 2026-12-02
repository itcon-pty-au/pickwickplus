package io.pickwick.plus

import io.pickwick.plus.data.Video
import io.pickwick.plus.ui.BoardViewModel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * merge() is the RSS→extractor swap at the heart of a card's shelf: an
 * RSS-only video must survive, a colliding id must resolve to the
 * extractor's (richer) record, and the result must stay newest-first.
 */
class BoardMergeTest {

    private fun video(
        id: String,
        publishedMs: Long,
        durationSeconds: Long = 0,
        title: String = id
    ) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = title,
        channelName = "Channel",
        channelId = "UC1",
        durationSeconds = durationSeconds,
        publishedMs = publishedMs,
        thumbnailUrl = null
    )

    @Test
    fun rssOnlyItemSurvivesUnionMerge() {
        val quick = listOf(video("aaaaaaaaaaa", publishedMs = 1_000))
        val full = listOf(video("bbbbbbbbbbb", publishedMs = 2_000))
        val merged = BoardViewModel.merge(quick, full)
        assertEquals(setOf("aaaaaaaaaaa", "bbbbbbbbbbb"), merged.map { it.id }.toSet())
    }

    @Test
    fun onIdCollisionExtractorSourcedItemWins() {
        val quick = listOf(video("aaaaaaaaaaa", publishedMs = 1_000, durationSeconds = 0))
        val full = listOf(video("aaaaaaaaaaa", publishedMs = 1_000, durationSeconds = 620))
        val merged = BoardViewModel.merge(quick, full)
        assertEquals(1, merged.size)
        assertEquals(620L, merged.single().durationSeconds)
    }

    @Test
    fun resultIsSortedNewestFirst() {
        val quick = listOf(
            video("aaaaaaaaaaa", publishedMs = 1_000),
            video("bbbbbbbbbbb", publishedMs = 3_000)
        )
        val full = listOf(video("ccccccccccc", publishedMs = 2_000))
        val merged = BoardViewModel.merge(quick, full)
        assertEquals(listOf("bbbbbbbbbbb", "ccccccccccc", "aaaaaaaaaaa"), merged.map { it.id })
    }
}
