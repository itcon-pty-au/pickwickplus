package io.pickwick.plus

import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.TopicRelevance
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The junk rules are the whole difference between a topic shelf and a scrape of
 * YouTube search, and they are pure functions — so they get pinned here rather
 * than discovered on the phone.
 */
class JunkFilterTest {

    private val now = 1_700_000_000_000L

    private fun video(
        id: String,
        durationSeconds: Long = 600,
        publishedMs: Long = now - 3_600_000,
        channelId: String = "UC1",
        url: String = "https://www.youtube.com/watch?v=$id"
    ) = Video(
        id = id,
        url = url,
        title = id,
        channelName = "Channel",
        channelId = channelId,
        durationSeconds = durationSeconds,
        publishedMs = publishedMs,
        thumbnailUrl = null
    )

    @Test
    fun shortsAreExcludedByDurationOrUrl() {
        assertTrue(JunkFilter.isShort(video("a", durationSeconds = 45)))
        assertTrue(JunkFilter.isShort(video("b", url = "https://www.youtube.com/shorts/bbbbbbbbbbb")))
        assertFalse(JunkFilter.isShort(video("c", durationSeconds = 91)))
    }

    @Test
    fun shortsBoundaryIsExclusiveOfTheMaxSecondsConstant() {
        // SHORTS_MAX_SECONDS (90) is a Short cut-off, not a Short duration: a
        // video *at* 90s is already long enough to keep.
        assertTrue(JunkFilter.isShort(video("a", durationSeconds = 89)))
        assertFalse(JunkFilter.isShort(video("b", durationSeconds = 90)))
    }

    @Test
    fun unknownDurationSurvivesFeedRulesButNotSearchRules() {
        // RSS carries no durations, so 0 must not be read as "suspiciously short".
        val rssEntry = video("a", durationSeconds = 0)
        assertTrue(JunkFilter.keepFeedVideo(rssEntry))
        assertFalse(JunkFilter.keepSearchVideo(rssEntry))
    }

    @Test
    fun searchRuleEnforcesTheThreeMinuteFloor() {
        assertFalse(JunkFilter.keepSearchVideo(video("a", durationSeconds = 179)))
        assertTrue(JunkFilter.keepSearchVideo(video("b", durationSeconds = 180)))
    }

    @Test
    fun topicSearchPassKeepsKnownChannelHitsButDropsWatchedAndJunk() {
        val candidates = listOf(
            video("known000000", channelId = "UCknown"),
            video("watched0000", channelId = "UCother"),
            video("short000000", durationSeconds = 45, channelId = "UCother"),
            video("keeper00000", channelId = "UCother")
        )
        val hits = JunkFilter.topicSearchPass(
            candidates = candidates,
            knownChannelIds = setOf("UCknown"),
            knownChannelNames = emptySet(),
            watchedIds = setOf("watched0000")
        )
        // Search is the primary source now: a hit from an admitted channel is
        // a normal shelf video (kept, unbadged), not a duplicate to drop.
        assertEquals(listOf("known000000", "keeper00000"), hits.map { it.id })
        assertFalse(hits[0].fromNewChannel)
        assertTrue(hits[1].fromNewChannel)
    }

    @Test
    fun topicSearchPassIsDedupedButNotCapped() {
        val many = (1..12).map {
            video(String.format(java.util.Locale.ROOT, "id%09d", it))
        }
        val hits = JunkFilter.topicSearchPass(
            many + many, emptySet(), emptySet(), emptySet()
        )
        assertEquals(12, hits.size)
        assertEquals(hits.map { it.id }.distinct(), hits.map { it.id })
    }

    // --- evolving channel set ---

    @Test
    fun evolveChannelsAdmitsOnTopicHitsAndKeepsTheSeedOrder() {
        val terms = TopicRelevance.terms("woodworking")
        val hits = listOf(
            video("a0000000000", channelId = "UCnew1").copy(title = "Woodworking bench build"),
            video("b0000000000", channelId = "UCnew2").copy(title = "My cat compilation"),
            video("c0000000000", channelId = "UCseed").copy(title = "Woodworking again")
        )
        val evolved = TopicRelevance.evolveChannels(listOf("UCseed"), hits, terms)
        assertEquals(listOf("UCseed", "UCnew1"), evolved)
    }

    @Test
    fun topicFeedVideosNeedTheirOwnOnTopicTitle() {
        // The device-measured regression: a channel admitted for one on-topic
        // upload must not push its unrelated back catalogue onto the shelf.
        val terms = TopicRelevance.terms("AI")
        val onTopic = video("a0000000000").copy(title = "How AI models actually work")
        val offTopic = video("b0000000000").copy(title = "BERAPA PERSEN JATUH CINTA")
        assertTrue(JunkFilter.keepTopicFeedVideo(onTopic, terms))
        assertFalse(JunkFilter.keepTopicFeedVideo(offTopic, terms))
        // Channel cards keep using the looser rule — the user asked for that
        // channel, so everything it uploads belongs.
        assertTrue(JunkFilter.keepFeedVideo(offTopic))
    }

    @Test
    fun evolveChannelsAdmitsAtMostAHandfulPerLoad() {
        val terms = TopicRelevance.terms("woodworking")
        val hits = (1..12).map {
            video(String.format(java.util.Locale.ROOT, "id%09d", it), channelId = "UCnew$it")
                .copy(title = "woodworking $it")
        }
        val evolved = TopicRelevance.evolveChannels(emptyList(), hits, terms)
        assertEquals(TopicRelevance.MAX_ADMITTED_PER_LOAD, evolved.size)
    }

    @Test
    fun evolveChannelsRespectsTheCeilingAndBlankIds() {
        val terms = TopicRelevance.terms("woodworking")
        val full = (1..TopicRelevance.MAX_EVOLVED_CHANNELS).map { "UC$it" }
        val hit = video("a0000000000", channelId = "UCmore").copy(title = "woodworking")
        assertEquals(full, TopicRelevance.evolveChannels(full, listOf(hit), terms))
        val blank = video("b0000000000", channelId = "").copy(title = "woodworking")
        assertEquals(
            listOf("UCseed"),
            TopicRelevance.evolveChannels(listOf("UCseed"), listOf(blank), terms)
        )
    }

    // --- discovery relevance ---

    @Test
    fun termsDropShortNoiseWordsAndSplitOnPunctuation() {
        assertEquals(listOf("wood", "turning"), TopicRelevance.terms("Wood-turning"))
        assertEquals(listOf("woodworking"), TopicRelevance.terms("woodworking of a"))
    }

    @Test
    fun twoTitleMatchesAdmitASmallChannel() {
        val titles = listOf("Woodworking basics", "Kitchen tour", "More woodworking")
        assertTrue(TopicRelevance.admits(titles, TopicRelevance.terms("woodworking"), 800))
    }

    @Test
    fun theSpikesImpostorChannelIsRejected() {
        // "D20 Woodworking" — the name matches, the uploads don't.
        val titles = listOf(
            "Best board games of 2024",
            "Painting miniatures",
            "Dice tower woodworking build" // one incidental hit
        )
        val terms = TopicRelevance.terms("woodworking")
        assertFalse(TopicRelevance.admits(titles, terms, subscriberCount = 900))
        // …unless it's big enough that one hit is a deliberate series.
        assertTrue(
            TopicRelevance.admits(titles, terms, TopicRelevance.LARGE_CHANNEL_SUBSCRIBERS)
        )
    }

    @Test
    fun noTitleMatchesIsNeverAdmittedRegardlessOfSize() {
        val titles = listOf("Board games", "Miniatures")
        assertFalse(
            TopicRelevance.admits(titles, TopicRelevance.terms("woodworking"), 5_000_000)
        )
    }

    @Test
    fun onlyTheRecentWindowCounts() {
        // A match at position 20 is history, not what the channel does now.
        val titles = List(19) { "unrelated" } + "woodworking bench"
        assertEquals(0, TopicRelevance.titleMatches(titles, TopicRelevance.terms("woodworking")))
    }

    @Test
    fun anyTermMatchesForMultiWordTopics() {
        val terms = TopicRelevance.terms("wood turning")
        val titles = listOf("Turning a bowl", "Turning a pen")
        assertTrue(TopicRelevance.admits(titles, terms, 100))
    }

    @Test
    fun allShortTermsFallBackToTheWholeQueryRatherThanEmptyingOut() {
        // Every word in "F1" is too short to survive the length filter on its
        // own — the whole trimmed query must still produce a usable term, or
        // discovery for entirely-short topics becomes impossible.
        assertEquals(listOf("f1"), TopicRelevance.terms("F1"))
        assertTrue(TopicRelevance.terms("AI").isNotEmpty())
        assertTrue(TopicRelevance.terms("3D").isNotEmpty())
    }

    @Test
    fun shortTermsMatchOnWordBoundaryNotAsASubstring() {
        val terms = TopicRelevance.terms("AI")
        assertFalse(
            TopicRelevance.titleMatches(listOf("Rain against the window"), terms) > 0
        )
        assertTrue(TopicRelevance.titleMatches(listOf("AI news"), terms) > 0)
    }

    @Test
    fun topicSearchPassRecognisesAKnownChannelByNameEvenWithABlankChannelId() {
        // The extractor-fallback path: a handle-form uploaderUrl means
        // channelId comes back blank, so id matching alone is a no-op — the
        // known-channel name must still unbadge it.
        val ownVideo = video("own00000000", channelId = "").copy(channelName = "Known Creator")
        val hits = JunkFilter.topicSearchPass(
            candidates = listOf(ownVideo),
            knownChannelIds = emptySet(),
            knownChannelNames = setOf("Known Creator"),
            watchedIds = emptySet()
        )
        assertFalse(hits.single().fromNewChannel)
    }

    @Test
    fun topicSearchPassNeverBadgesABlankChannelIdAsANewChannel() {
        val blank = video("blank000000", channelId = "")
        val hits = JunkFilter.topicSearchPass(
            candidates = listOf(blank),
            knownChannelIds = emptySet(),
            knownChannelNames = emptySet(),
            watchedIds = emptySet()
        )
        assertFalse(hits.single().fromNewChannel)
    }
}
