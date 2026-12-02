package io.pickwick.plus

import io.pickwick.plus.data.InnerTubeSearch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * InnerTube is a private API: the params blob and the response shape are the two
 * things that break when YouTube changes, so both are pinned here — the params
 * constant byte-exactly, the parser against a captured-shape fixture.
 */
class InnerTubeSearchTest {

    @Test
    fun paramsConstantDecodesToSortByDateThisWeekVideosOnly() {
        val bytes = Base64.getUrlDecoder()
            .decode(InnerTubeSearch.PARAMS_RECENT_VIDEOS_BY_DATE.padBase64())
            .map { it.toInt() and 0xff }
        //   08 02                   sortBy = UPLOAD_DATE
        //   12 04 08 03 10 01       filters { uploadDate = THIS_WEEK, type = VIDEO }
        // The window is the part YouTube actually honours — see the constant's
        // KDoc for the live measurements behind that.
        assertEquals(listOf(0x08, 0x02, 0x12, 0x04, 0x08, 0x03, 0x10, 0x01), bytes)
    }

    @Test
    fun requestBodyCarriesWebClientQueryAndParams() {
        val body = JSONObject(InnerTubeSearch.requestBody("woodworking", "2.20240718.01.00"))
        val client = body.getJSONObject("context").getJSONObject("client")
        assertEquals("WEB", client.getString("clientName"))
        assertEquals("2.20240718.01.00", client.getString("clientVersion"))
        assertEquals("woodworking", body.getString("query"))
        assertEquals(InnerTubeSearch.PARAMS_RECENT_VIDEOS_BY_DATE, body.getString("params"))
    }

    @Test
    fun requestBodyBuildsWithTheFallbackClientVersion() {
        // On the JVM test path YoutubeParsingHelper.getClientVersion() has no
        // Downloader configured and is unreachable, so dateSortedVideos() falls
        // back to FALLBACK_CLIENT_VERSION — this pins that the body still builds
        // and still carries a non-blank clientVersion in that case.
        val body = JSONObject(
            InnerTubeSearch.requestBody("woodworking", InnerTubeSearch.FALLBACK_CLIENT_VERSION)
        )
        val clientVersion = body.getJSONObject("context").getJSONObject("client")
            .getString("clientVersion")
        assertEquals(InnerTubeSearch.FALLBACK_CLIENT_VERSION, clientVersion)
        assertTrue(clientVersion.isNotBlank())
    }

    // --- relative time ---

    private val now = 1_700_000_000_000L

    @Test
    fun relativeTimesParseToApproximateEpochMillis() {
        assertEquals(now - 2 * 3_600_000L, InnerTubeSearch.parseRelativeTime("2 hours ago", now))
        assertEquals(now - 45_000L, InnerTubeSearch.parseRelativeTime("45 seconds ago", now))
        assertEquals(now - 3 * 86_400_000L, InnerTubeSearch.parseRelativeTime("3 days ago", now))
        assertEquals(now - 7 * 86_400_000L, InnerTubeSearch.parseRelativeTime("1 week ago", now))
        // Months and years are average-length approximations on purpose: the
        // value only ever sorts a shelf.
        assertEquals(now - 30 * 86_400_000L, InnerTubeSearch.parseRelativeTime("1 month ago", now))
        assertEquals(now - 2 * 365 * 86_400_000L, InnerTubeSearch.parseRelativeTime("2 years ago", now))
    }

    @Test
    fun singularAndStreamedPrefixesStillParse() {
        assertEquals(now - 3_600_000L, InnerTubeSearch.parseRelativeTime("1 hour ago", now))
        assertEquals(
            now - 5 * 86_400_000L,
            InnerTubeSearch.parseRelativeTime("Streamed 5 days ago", now)
        )
    }

    @Test
    fun streamedLiveAndPremieredPrefixesStillParse() {
        assertEquals(
            now - 8 * 3_600_000L,
            InnerTubeSearch.parseRelativeTime("Streamed live 8 hours ago", now)
        )
        assertEquals(
            now - 2 * 86_400_000L,
            InnerTubeSearch.parseRelativeTime("Premiered 2 days ago", now)
        )
    }

    @Test
    fun unparseableRelativeTimeIsZeroSoItSortsLast() {
        assertEquals(0L, InnerTubeSearch.parseRelativeTime(null, now))
        assertEquals(0L, InnerTubeSearch.parseRelativeTime("LIVE", now))
    }

    @Test
    fun durationsParseFromBadgeText() {
        assertEquals(754L, InnerTubeSearch.parseDuration("12:34"))
        assertEquals(3_723L, InnerTubeSearch.parseDuration("1:02:03"))
        assertEquals(0L, InnerTubeSearch.parseDuration(null))
        assertEquals(0L, InnerTubeSearch.parseDuration("LIVE"))
    }

    // --- response parsing ---

    /**
     * Trimmed to the shape that matters: the real nesting (contents →
     * sectionList → itemSection → videoRenderer), an ad slot, a *shelf* holding
     * a recommendation (which must be skipped — those aren't search results and
     * aren't recent), and an id-less renderer.
     */
    private val fixture = """
    {
      "contents": { "twoColumnSearchResultsRenderer": { "primaryContents": {
        "sectionListRenderer": { "contents": [ { "itemSectionRenderer": { "contents": [
          {
            "videoRenderer": {
              "videoId": "aaaaaaaaaaa",
              "title": { "runs": [ { "text": "Hand-cut " }, { "text": "dovetails" } ] },
              "ownerText": { "runs": [ { "text": "Bench Co",
                "navigationEndpoint": { "browseEndpoint": {
                  "browseId": "UCAAAAAAAAAAAAAAAAAAAAAA" } } } ] },
              "lengthText": { "simpleText": "18:20" },
              "publishedTimeText": { "simpleText": "2 hours ago" },
              "viewCountText": { "simpleText": "1,234,567 views" },
              "thumbnail": { "thumbnails": [
                { "url": "https://i.ytimg.com/vi/aaaaaaaaaaa/small.jpg", "width": 168 },
                { "url": "https://i.ytimg.com/vi/aaaaaaaaaaa/big.jpg", "width": 720 } ] }
            }
          },
          { "adSlotRenderer": { "irrelevant": true } },
          { "shelfRenderer": { "content": { "verticalListRenderer": { "items": [
            { "videoRenderer": {
                "videoId": "bbbbbbbbbbb",
                "title": { "simpleText": "Sharpening a plane iron" },
                "longBylineText": { "runs": [ { "text": "Shop Notes",
                  "navigationEndpoint": { "browseEndpoint": {
                    "browseId": "UCBBBBBBBBBBBBBBBBBBBBBB" } } } ] },
                "lengthText": { "simpleText": "1:04" },
                "publishedTimeText": { "simpleText": "1 day ago" }
            } }
          ] } } } },
          { "videoRenderer": { "title": { "simpleText": "No id here" } } }
        ] } } ] }
      } } }
    }
    """.trimIndent()

    @Test
    fun parsesTheResultListAndSkipsShelvesAdsAndIdLessRenderers() {
        val videos = InnerTubeSearch.parseSearch(fixture, now)!!
        assertEquals(listOf("aaaaaaaaaaa"), videos.map { it.id })

        val first = videos[0]
        assertEquals("Hand-cut dovetails", first.title)
        assertEquals("Bench Co", first.channelName)
        assertEquals("UCAAAAAAAAAAAAAAAAAAAAAA", first.channelId)
        assertEquals(1_100L, first.durationSeconds)
        assertEquals(now - 2 * 3_600_000L, first.publishedMs)
        // Largest thumbnail wins — the cells are up to 240dp wide.
        assertTrue(first.thumbnailUrl!!.endsWith("big.jpg"))
        assertEquals("https://www.youtube.com/watch?v=aaaaaaaaaaa", first.url)
        assertEquals(1_234_567L, first.viewCount)
    }

    @Test
    fun viewCountsParseFromViewCountText() {
        assertEquals(1_234_567L, InnerTubeSearch.parseViewCount("1,234,567 views"))
        assertEquals(42L, InnerTubeSearch.parseViewCount("42 views"))
        assertEquals(0L, InnerTubeSearch.parseViewCount("No views"))
        assertEquals(-1L, InnerTubeSearch.parseViewCount(null))
        assertEquals(-1L, InnerTubeSearch.parseViewCount("views"))
    }

    @Test
    fun aReshuffledResponseFallsBackToTheGenericScan() {
        // Same renderers, unknown wrapper: the known path finds nothing, so the
        // rescue scan digs them out (ordering no longer guaranteed, by design).
        val reshuffled = fixture.replace(
            "twoColumnSearchResultsRenderer",
            "someNewSearchResultsRendererV2"
        )
        val videos = InnerTubeSearch.parseSearch(reshuffled, now)!!
        assertEquals(setOf("aaaaaaaaaaa", "bbbbbbbbbbb"), videos.map { it.id }.toSet())
        val nested = videos.single { it.id == "bbbbbbbbbbb" }
        assertEquals("Shop Notes", nested.channelName)
        assertEquals("UCBBBBBBBBBBBBBBBBBBBBBB", nested.channelId)
        // No thumbnail block on that one: derived from the id rather than null.
        assertTrue(nested.thumbnailUrl!!.contains("bbbbbbbbbbb"))
        // And its 1:04 duration is exactly what the fresh pass exists to drop.
        assertEquals(
            listOf("aaaaaaaaaaa"),
            videos.filter { io.pickwick.plus.data.JunkFilter.keepSearchVideo(it) }.map { it.id }
        )
    }

    @Test
    fun malformedResponseYieldsNullRatherThanThrowing() {
        assertNull(InnerTubeSearch.parseSearch("not json", now))
        assertNull(InnerTubeSearch.parseSearch("", now))
        // Valid JSON with nothing recognisable is an empty list, not a crash.
        assertEquals(0, InnerTubeSearch.parseSearch("{\"contents\":{}}", now)!!.size)
    }

    /** base64url without padding is what YouTube's own URLs carry. */
    private fun String.padBase64(): String =
        this + "=".repeat((4 - length % 4) % 4)
}
