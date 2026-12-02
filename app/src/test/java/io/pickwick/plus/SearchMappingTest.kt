package io.pickwick.plus

import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.YouTubeRepository
import io.pickwick.plus.ui.formatAge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Open search's pure logic: how extractor items become result rows, and what
 * open search refuses to show. Every InfoItem here is hand-built — the mapping
 * is deliberately separated from the fetch so it can be pinned without a
 * network round trip or an extractor session.
 */
class SearchMappingTest {

    private val youtubeServiceId = 0

    private fun streamItem(
        id: String,
        uploaderUrl: String? = "https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa",
        duration: Long = 600,
        uploader: String = "Some Channel"
    ) = StreamInfoItem(
        youtubeServiceId,
        "https://www.youtube.com/watch?v=$id",
        "Title of $id",
        StreamType.VIDEO_STREAM
    ).apply {
        this.uploaderUrl = uploaderUrl
        this.uploaderName = uploader
        this.duration = duration
    }

    @Test
    fun videoResultsCarryTheirOwnUploaderId() {
        val page = YouTubeRepository.mapSearchItems(listOf(streamItem("aaaaaaaaaaa")), null)
        assertEquals(1, page.videos.size)
        val video = page.videos.single()
        assertEquals("aaaaaaaaaaa", video.id)
        assertEquals("UCaaaaaaaaaaaaaaaaaaaaaa", video.channelId)
        assertEquals("Some Channel", video.channelName)
        assertEquals(600L, video.durationSeconds)
        // Thumbnail derived from the id, matching what the RSS path synthesises,
        // so the same video reached both ways is one cache entry.
        assertEquals(
            "https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg",
            video.thumbnailUrl
        )
        assertNull(page.nextPage)
        assertTrue(page.channels.isEmpty())
        assertTrue(page.playlists.isEmpty())
    }

    @Test
    fun handleFormUploaderUrlLeavesTheChannelIdBlankRatherThanGuessing() {
        val page = YouTubeRepository.mapSearchItems(
            listOf(streamItem("bbbbbbbbbbb", uploaderUrl = "https://www.youtube.com/@veritasium")),
            null
        )
        val video = page.videos.single()
        assertEquals("", video.channelId)
        // The handle URL itself is preserved so "Add channel card" has
        // something to lazily resolve, even with no UC… id parsed out of it.
        assertEquals("https://www.youtube.com/@veritasium", video.channelUrl)
    }

    @Test
    fun itemsWithNoUrlAreSkippedRatherThanFailingTheWholePage() {
        val noUrl = StreamInfoItem(
            youtubeServiceId, "", "No URL", StreamType.VIDEO_STREAM
        ).apply {
            uploaderUrl = "https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa"
            uploaderName = "Some Channel"
            duration = 600
        }
        val page = YouTubeRepository.mapSearchItems(
            listOf(streamItem("ccccccccccc"), noUrl),
            null
        )
        assertEquals(1, page.videos.size)
        assertEquals("ccccccccccc", page.videos.single().id)
    }

    @Test
    fun aNonNullNextPageMeansMoreResultsAreAvailable() {
        val fakePage = org.schabi.newpipe.extractor.Page("https://example.com/next")
        val page = YouTubeRepository.mapSearchItems(listOf(streamItem("ddddddddddd")), fakePage)
        assertEquals(fakePage, page.nextPage)
    }

    @Test
    fun channelResultsExtractUcIdsAndLeaveHandlesForLazyResolution() {
        val withId = ChannelInfoItem(
            youtubeServiceId,
            "https://www.youtube.com/channel/UCbbbbbbbbbbbbbbbbbbbbbb",
            "By Id"
        ).apply { subscriberCount = 12_345 }
        val withHandle = ChannelInfoItem(
            youtubeServiceId,
            "https://www.youtube.com/@byhandle",
            "By Handle"
        ).apply { subscriberCount = -1 }

        val page = YouTubeRepository.mapSearchItems(listOf(withId, withHandle), null)
        assertEquals(2, page.channels.size)
        assertEquals("UCbbbbbbbbbbbbbbbbbbbbbb", page.channels[0].channelId)
        assertEquals(12_345L, page.channels[0].subscriberCount)
        // Not dropped: a handle-only hit is a real channel, resolved lazily when
        // (and only when) the user turns it into a card.
        assertNull(page.channels[1].channelId)
        assertEquals("https://www.youtube.com/@byhandle", page.channels[1].url)
    }

    @Test
    fun playlistResultsKeepTheUploaderSoItCanBecomeACard() {
        val item = PlaylistInfoItem(
            youtubeServiceId,
            "https://www.youtube.com/playlist?list=PL123",
            "Best of"
        ).apply {
            uploaderName = "Some Channel"
            uploaderUrl = "https://www.youtube.com/channel/UCaaaaaaaaaaaaaaaaaaaaaa"
            streamCount = 42
        }
        val page = YouTubeRepository.mapSearchItems(listOf(item), null)
        val playlist = page.playlists.single()
        assertEquals("Best of", playlist.name)
        assertEquals("Some Channel", playlist.uploaderName)
        assertEquals(42L, playlist.videoCount)
        assertTrue(page.videos.isEmpty())
    }

    @Test
    fun blankPlaylistUploaderBecomesNullSoTheCardActionCanBeDisabled() {
        val item = PlaylistInfoItem(
            youtubeServiceId, "https://www.youtube.com/playlist?list=PL9", "Anon"
        ).apply {
            uploaderName = "  "
            uploaderUrl = ""
        }
        val playlist = YouTubeRepository.mapSearchItems(listOf(item), null).playlists.single()
        assertNull(playlist.uploaderName)
        assertNull(playlist.uploaderUrl)
    }

    @Test
    fun mixedItemsSortThemselvesIntoTheirOwnLists() {
        val page = YouTubeRepository.mapSearchItems(
            listOf(
                streamItem("ccccccccccc"),
                ChannelInfoItem(youtubeServiceId, "https://www.youtube.com/@x", "X"),
                PlaylistInfoItem(youtubeServiceId, "https://www.youtube.com/playlist?list=P", "P")
            ),
            null
        )
        assertEquals(1, page.videos.size)
        assertEquals(1, page.channels.size)
        assertEquals(1, page.playlists.size)
    }

    // --- what open search refuses to show ---

    private fun video(durationSeconds: Long, url: String = "https://www.youtube.com/watch?v=x") =
        Video(
            id = "x", url = url, title = "t", channelName = "c", channelId = "UC1",
            durationSeconds = durationSeconds, publishedMs = 1L, thumbnailUrl = null
        )

    @Test
    fun openSearchDropsShortsAndUnknownDurationsButKeepsShortRealVideos() {
        assertFalse(JunkFilter.keepOpenSearchVideo(video(45)))
        assertFalse(
            JunkFilter.keepOpenSearchVideo(
                video(600, url = "https://www.youtube.com/shorts/aaaaaaaaaaa")
            )
        )
        // Duration 0 from a search result is a live stream / premiere / unparsed
        // renderer, not an RSS entry — nothing to sit down to.
        assertFalse(JunkFilter.keepOpenSearchVideo(video(0)))
        // Looser than the topic fresh pass on purpose: the user asked for this.
        assertTrue(JunkFilter.keepOpenSearchVideo(video(120)))
        assertFalse(JunkFilter.keepSearchVideo(video(120)))
    }

    // --- relative ages ---

    @Test
    fun agesRoundDownToTheLargestWholeUnit() {
        val now = 1_700_000_000_000L
        fun ago(ms: Long) = formatAge(now - ms, now)
        assertEquals("", formatAge(0, now))
        assertEquals("just now", ago(30_000))
        assertEquals("5 minutes ago", ago(5 * 60_000))
        assertEquals("1 hour ago", ago(90 * 60_000))
        assertEquals("3 days ago", ago(3L * 86_400_000))
        assertEquals("2 weeks ago", ago(15L * 86_400_000))
        assertEquals("1 month ago", ago(31L * 86_400_000))
        assertEquals("2 years ago", ago(800L * 86_400_000))
    }

    @Test
    fun futureTimestampsDoNotRenderNegativeAges() {
        val now = 1_700_000_000_000L
        assertEquals("just now", formatAge(now + 60_000, now))
    }
}
