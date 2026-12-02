package io.pickwick.plus

import io.pickwick.plus.data.SponsorBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** URL → video-id extraction feeding the SponsorBlock lookup. */
class SponsorBlockTest {

    @Test
    fun `extracts ids from the page-url forms the board actually carries`() {
        assertEquals(
            "dQw4w9WgXcQ",
            SponsorBlock.videoIdOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            SponsorBlock.videoIdOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLx")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            SponsorBlock.videoIdOf("https://youtu.be/dQw4w9WgXcQ?t=10")
        )
    }

    @Test
    fun `local and sideloaded uris have no id — lookup is skipped, not attempted`() {
        assertNull(SponsorBlock.videoIdOf("content://com.android.providers/video/17"))
        assertNull(SponsorBlock.videoIdOf("file:///data/user/0/io.pickwick.plus/files/abc.mp4"))
    }

    // --- response parsing ---------------------------------------------------

    private fun body(vararg videos: String) = "[${videos.joinToString(",")}]"

    private fun video(id: String, vararg segments: String) =
        """{"videoID":"$id","segments":[${segments.joinToString(",")}]}"""

    private fun seg(start: Double, end: Double, action: String = "skip") =
        """{"actionType":"$action","segment":[$start,$end]}"""

    @Test
    fun `other videos sharing the hash prefix are ignored`() {
        val segments = SponsorBlock.parse(
            body(video("otherVideo1", seg(0.0, 30.0)), video("myVideo0001", seg(5.0, 10.0))),
            "myVideo0001"
        )
        assertEquals(listOf(SponsorBlock.Segment(5_000, 10_000)), segments)
    }

    @Test
    fun `non-skip actions and sub-second marks are dropped`() {
        val segments = SponsorBlock.parse(
            body(
                video(
                    "myVideo0001",
                    seg(1.0, 60.0, action = "mute"),
                    seg(1.0, 60.0, action = "full"),
                    seg(70.0, 70.5), // sub-second: not worth a visible seek
                    seg(80.0, 90.0)
                )
            ),
            "myVideo0001"
        )
        assertEquals(listOf(SponsorBlock.Segment(80_000, 90_000)), segments)
    }

    @Test
    fun `overlapping and adjacent segments merge into one jump`() {
        val segments = SponsorBlock.parse(
            body(
                video(
                    "myVideo0001",
                    seg(10.0, 20.0),
                    seg(15.0, 30.0), // overlaps the first
                    seg(30.0, 40.0), // touches the merged end exactly
                    seg(50.0, 60.0) // separate
                )
            ),
            "myVideo0001"
        )
        assertEquals(
            listOf(
                SponsorBlock.Segment(10_000, 40_000),
                SponsorBlock.Segment(50_000, 60_000)
            ),
            segments
        )
    }

    @Test
    fun `a contained segment never shrinks the merged stretch`() {
        val segments = SponsorBlock.parse(
            body(video("myVideo0001", seg(10.0, 40.0), seg(15.0, 20.0))),
            "myVideo0001"
        )
        assertEquals(listOf(SponsorBlock.Segment(10_000, 40_000)), segments)
    }

    // --- segmentToSkip -------------------------------------------------------

    @Test
    fun `a position inside a segment is the one to skip`() {
        val segments = listOf(SponsorBlock.Segment(10_000, 20_000))
        assertEquals(segments[0], SponsorBlock.segmentToSkip(15_000, segments))
    }

    @Test
    fun `landing exactly on a segment's start still matches`() {
        val segments = listOf(SponsorBlock.Segment(10_000, 20_000))
        assertEquals(segments[0], SponsorBlock.segmentToSkip(10_000, segments))
    }

    @Test
    fun `a position outside every segment matches nothing`() {
        val segments = listOf(SponsorBlock.Segment(10_000, 20_000))
        assertNull(SponsorBlock.segmentToSkip(5_000, segments))
        assertNull(SponsorBlock.segmentToSkip(25_000, segments))
    }

    @Test
    fun `the 300ms tail guard blocks a re-match while the skip-seek settles`() {
        val segments = listOf(SponsorBlock.Segment(10_000, 20_000))
        // Comfortably inside the guard window: no match.
        assertNull(SponsorBlock.segmentToSkip(19_800, segments))
        // Just outside the guard window: still matches, still worth skipping.
        assertEquals(segments[0], SponsorBlock.segmentToSkip(19_699, segments))
        // Exactly on the end: never matches.
        assertNull(SponsorBlock.segmentToSkip(20_000, segments))
    }

    @Test
    fun `a segment covering the current end of playback still matches`() {
        val segments = listOf(SponsorBlock.Segment(0, 100_000))
        assertEquals(segments[0], SponsorBlock.segmentToSkip(0, segments))
        assertEquals(segments[0], SponsorBlock.segmentToSkip(99_000, segments))
    }

    // --- lookupUrl -------------------------------------------------------------

    @Test
    fun `lookup url carries a 4-char hex hash prefix and the categories as a json literal`() {
        val url = SponsorBlock.lookupUrl("dQw4w9WgXcQ", listOf("sponsor", "intro"))
        val prefix = Regex("""/api/skipSegments/([0-9a-f]+)\?""").find(url)?.groupValues?.get(1)
        assertEquals(4, prefix?.length)
        assertEquals(true, url.contains("categories=%5B%22sponsor%22%2C%22intro%22%5D"))
    }

    @Test
    fun `lookup url is stable for the same video id`() {
        val a = SponsorBlock.lookupUrl("dQw4w9WgXcQ", SponsorBlock.CATEGORIES)
        val b = SponsorBlock.lookupUrl("dQw4w9WgXcQ", SponsorBlock.CATEGORIES)
        assertEquals(a, b)
    }

    @Test
    fun `garbage and empty bodies read as no segments`() {
        assertEquals(emptyList<SponsorBlock.Segment>(), SponsorBlock.parse("", "myVideo0001"))
        assertEquals(emptyList<SponsorBlock.Segment>(), SponsorBlock.parse("<html>502</html>", "x"))
        assertEquals(emptyList<SponsorBlock.Segment>(), SponsorBlock.parse("[]", "myVideo0001"))
        assertEquals(
            emptyList<SponsorBlock.Segment>(),
            SponsorBlock.parse("""[{"videoID":"myVideo0001"}]""", "myVideo0001")
        )
    }
}
