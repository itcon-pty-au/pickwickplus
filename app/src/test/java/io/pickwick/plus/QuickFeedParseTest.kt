package io.pickwick.plus

import io.pickwick.plus.data.YouTubeRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The RSS quick feed is the board's first paint, so its regex parse is the one
 * piece of the fetch worth testing offline: a shape change upstream shows up
 * here rather than as an empty shelf.
 */
class QuickFeedParseTest {

    private val feed = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015">
          <title>Veritasium</title>
          <entry>
            <id>yt:video:aaaaaaaaaaa</id>
            <yt:videoId>aaaaaaaaaaa</yt:videoId>
            <yt:channelId>UCHnyfMqiRRG1u-2MsSQLbXA</yt:channelId>
            <title>Why &amp; how it works &lt;fast&gt;</title>
            <author><name>Veritasium</name></author>
            <published>2024-03-01T15:04:05+00:00</published>
          </entry>
          <entry>
            <id>yt:video:bbbbbbbbbbb</id>
            <yt:videoId>bbbbbbbbbbb</yt:videoId>
            <title>Second video</title>
            <author><name>Veritasium</name></author>
            <published>2024-02-01T00:00:00+00:00</published>
          </entry>
        </feed>
    """.trimIndent()

    @Test
    fun parsesEntriesInFeedOrder() {
        // Feed order here is deliberately NOT chronological (middle entry is
        // the newest) — parseQuickFeed must preserve feed order regardless of
        // publish date, since sorting is the merge step's job, not the parser's.
        val outOfOrderFeed = """
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015">
              <entry>
                <yt:videoId>aaaaaaaaaaa</yt:videoId>
                <title>Why &amp; how it works &lt;fast&gt;</title>
                <author><name>Veritasium</name></author>
                <published>2024-02-01T00:00:00+00:00</published>
              </entry>
              <entry>
                <yt:videoId>ccccccccccc</yt:videoId>
                <title>Newest but listed second</title>
                <author><name>Veritasium</name></author>
                <published>2024-03-01T15:04:05+00:00</published>
              </entry>
              <entry>
                <yt:videoId>bbbbbbbbbbb</yt:videoId>
                <title>Second video</title>
                <author><name>Veritasium</name></author>
                <published>2024-01-01T00:00:00+00:00</published>
              </entry>
            </feed>
        """.trimIndent()
        val videos = YouTubeRepository.parseQuickFeed(outOfOrderFeed, "UCHnyfMqiRRG1u-2MsSQLbXA")
        assertEquals(3, videos.size)
        assertEquals("aaaaaaaaaaa", videos[0].id)
        assertEquals("https://www.youtube.com/watch?v=aaaaaaaaaaa", videos[0].url)
        assertEquals("Veritasium", videos[0].channelName)
        assertEquals("ccccccccccc", videos[1].id)
        assertEquals("bbbbbbbbbbb", videos[2].id)
        // The card's channel, not one scraped per entry.
        assertEquals("UCHnyfMqiRRG1u-2MsSQLbXA", videos[1].channelId)
        // Newest by publish date is entry 2, but feed order must still be 0,1,2.
        assertTrue(videos[1].publishedMs > videos[0].publishedMs)
        assertTrue(videos[0].publishedMs > videos[2].publishedMs)
    }

    @Test
    fun unescapesXmlEntitiesInTitles() {
        val videos = YouTubeRepository.parseQuickFeed(feed, "UC1")
        assertEquals("Why & how it works <fast>", videos[0].title)
    }

    @Test
    fun parsesPublishedDateForShelfOrdering() {
        val videos = YouTubeRepository.parseQuickFeed(feed, "UC1")
        assertTrue(videos[0].publishedMs > videos[1].publishedMs)
        // 2024-03-01T15:04:05Z
        assertEquals(1709305445000L, videos[0].publishedMs)
    }

    @Test
    fun thumbnailIsSynthesizedFromVideoId() {
        val videos = YouTubeRepository.parseQuickFeed(feed, "UC1")
        assertEquals("https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg", videos[0].thumbnailUrl)
    }

    @Test
    fun malformedFeedYieldsNothingRatherThanThrowing() {
        assertTrue(YouTubeRepository.parseQuickFeed("", "UC1").isEmpty())
        assertTrue(YouTubeRepository.parseQuickFeed("<html>429</html>", "UC1").isEmpty())
        // An entry without a video id is skipped, not fatal to the rest.
        val partial = "<entry><title>No id</title></entry>" +
            "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title></entry>"
        assertEquals(1, YouTubeRepository.parseQuickFeed(partial, "UC1").size)
    }

    @Test
    fun missingPublishedDateIsZeroNotAFailure() {
        val entry = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title></entry>"
        assertEquals(0L, YouTubeRepository.parseQuickFeed(entry, "UC1").single().publishedMs)
    }

    @Test
    fun parsesViewCountFromMediaStatistics() {
        val entry = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title>" +
            "<media:group><media:community>" +
            "<media:statistics views=\"123456\"/>" +
            "</media:community></media:group></entry>"
        assertEquals(123456L, YouTubeRepository.parseQuickFeed(entry, "UC1").single().viewCount)
    }

    @Test
    fun missingViewCountIsMinusOneNotAFailure() {
        val entry = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title></entry>"
        assertEquals(-1L, YouTubeRepository.parseQuickFeed(entry, "UC1").single().viewCount)
    }

    @Test
    fun parsesZSuffixedPublishedDate() {
        // Instant.parse handles "Z" fine, but OffsetDateTime.parse must too —
        // this is the offset-style Android actually hands the RSS parser.
        val entry = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title>" +
            "<published>2024-03-01T15:04:05Z</published></entry>"
        assertEquals(1709305445000L, YouTubeRepository.parseQuickFeed(entry, "UC1").single().publishedMs)
    }

    @Test
    fun parsesNonUtcOffsetPublishedDate() {
        // The Android bug this guards against: Instant.parse throws on a
        // "+02:00"-style offset, which OffsetDateTime.parse must accept.
        val entryUtc = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title>" +
            "<published>2024-03-01T15:04:05+00:00</published></entry>"
        val entryOffset = "<entry><yt:videoId>ccccccccccc</yt:videoId><title>Good</title>" +
            "<published>2024-03-01T15:04:05+02:00</published></entry>"
        val utcMs = YouTubeRepository.parseQuickFeed(entryUtc, "UC1").single().publishedMs
        val offsetMs = YouTubeRepository.parseQuickFeed(entryOffset, "UC1").single().publishedMs
        // Same wall-clock time, different offset: the epoch values must differ
        // by exactly the two-hour shift, proving the offset was actually honored.
        assertEquals(2 * 60 * 60 * 1000L, utcMs - offsetMs)
        assertTrue(utcMs != offsetMs)
    }
}
