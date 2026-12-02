package io.pickwick.plus

import io.pickwick.plus.data.DownloadStore
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadStoreTest {

    private val video = Video(
        id = "dQw4w9WgXcQ",
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        title = "A video",
        channelName = "A channel",
        channelId = "UC123",
        channelUrl = "https://www.youtube.com/@achannel",
        durationSeconds = 212,
        publishedMs = 1_724_000_000_000,
        thumbnailUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
        viewCount = 1_500_000
    )

    @Test
    fun `entry round-trips through encode and decode`() {
        val entry = DownloadStore.Entry(
            video = video,
            status = DownloadStore.STATUS_DONE,
            savedAtMs = 1_724_100_000_000,
            totalBytes = 123_456_789,
            hasAudio = true,
            error = "HTTP 403",
            videoClen = 987_654_321,
            audioClen = 12_345_678
        )
        assertEquals(entry, DownloadStore.decode(DownloadStore.encode(entry)))
    }

    @Test
    fun `entry written before clen pinning existed decodes with unknown clens`() {
        val old = DownloadStore.Entry(
            video = video,
            status = DownloadStore.STATUS_DOWNLOADING,
            savedAtMs = 1,
            totalBytes = 0,
            hasAudio = false
        )
        // Simulate a pre-pinning catalog entry: strip the clen keys.
        val json = org.json.JSONObject(DownloadStore.encode(old))
            .apply { remove("videoClen"); remove("audioClen") }
            .toString()
        val decoded = DownloadStore.decode(json)!!
        assertEquals(-1, decoded.videoClen)
        assertEquals(-1, decoded.audioClen)
    }

    @Test
    fun `audio-only flag round-trips, and older entries decode as full downloads`() {
        val entry = DownloadStore.Entry(
            video = video,
            status = DownloadStore.STATUS_DONE,
            savedAtMs = 1,
            totalBytes = 3_400_000,
            hasAudio = true,
            audioClen = 3_400_000,
            audioOnly = true
        )
        assertEquals(entry, DownloadStore.decode(DownloadStore.encode(entry)))
        val old = org.json.JSONObject(DownloadStore.encode(entry))
            .apply { remove("audioOnly") }
            .toString()
        assertEquals(false, DownloadStore.decode(old)!!.audioOnly)
    }

    @Test
    fun `downloading entry with defaults round-trips`() {
        val entry = DownloadStore.Entry(
            video = video.copy(channelUrl = null, thumbnailUrl = null, viewCount = -1),
            status = DownloadStore.STATUS_DOWNLOADING,
            savedAtMs = 1,
            totalBytes = 0,
            hasAudio = false
        )
        assertEquals(entry, DownloadStore.decode(DownloadStore.encode(entry)))
    }

    @Test
    fun `garbage and blanks decode to null, not a crash`() {
        assertNull(DownloadStore.decode(""))
        assertNull(DownloadStore.decode("not json"))
        assertNull(DownloadStore.decode("{}"))
        // A status-less entry is unusable — no way to know if files are complete.
        assertNull(DownloadStore.decode("""{"id":"abc"}"""))
        // An id-less entry has no files to point at.
        assertNull(DownloadStore.decode("""{"status":"done"}"""))
    }
}
