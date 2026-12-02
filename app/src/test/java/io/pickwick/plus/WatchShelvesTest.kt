package io.pickwick.plus

import io.pickwick.plus.data.ContinueWatchingStore
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.VideoJson
import io.pickwick.plus.data.WatchLaterStore
import io.pickwick.plus.data.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchShelvesTest {

    private fun video(id: String, title: String = "t-$id") = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = title,
        channelName = "chan",
        channelId = "UC$id",
        durationSeconds = 120,
        publishedMs = 1_000,
        thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
        viewCount = 42
    )

    // --- Watch Later ---

    @Test
    fun `toggle adds at the front`() {
        val list = WatchLaterStore.toggled(listOf(video("a")), video("b"))
        assertEquals(listOf("b", "a"), list.map { it.id })
    }

    @Test
    fun `toggle removes an existing entry`() {
        val list = WatchLaterStore.toggled(listOf(video("a"), video("b")), video("a"))
        assertEquals(listOf("b"), list.map { it.id })
    }

    @Test
    fun `watch later survives an encode-decode roundtrip`() {
        val original = listOf(video("a"), video("b"))
        val decoded = WatchLaterStore.decode(VideoJson.encodeList(original).toString())
        assertEquals(original, decoded)
    }

    @Test
    fun `garbage decodes to an empty list`() {
        assertTrue(WatchLaterStore.decode("not json").isEmpty())
        assertTrue(WatchLaterStore.decode("").isEmpty())
    }

    // --- Continue Watching ---

    @Test
    fun `recording moves a replayed video to the front`() {
        val list = ContinueWatchingStore.recorded(
            listOf(video("a"), video("b")), video("b")
        )
        assertEquals(listOf("b", "a"), list.map { it.id })
        assertEquals(2, list.size)
    }

    @Test
    fun `recording is bounded`() {
        var list = emptyList<Video>()
        repeat(ContinueWatchingStore.MAX_ENTRIES + 10) { i ->
            list = ContinueWatchingStore.recorded(list, video("v$i"))
        }
        assertEquals(ContinueWatchingStore.MAX_ENTRIES, list.size)
        // Newest survives, oldest fell off.
        assertEquals("v59", list.first().id)
    }

    @Test
    fun `shelf keeps only mid-watch videos, most recent first`() {
        val snapshots = listOf(
            video("untouched"),
            video("finished"),
            video("barely"),
            video("old-half"),
            video("new-half")
        )
        val progress = mapOf(
            "finished" to WatchProgress(100, 100, lastWatchedAt = 50),
            "barely" to WatchProgress(0, 100, lastWatchedAt = 40),
            "old-half" to WatchProgress(50, 100, lastWatchedAt = 10),
            "new-half" to WatchProgress(50, 100, lastWatchedAt = 20)
        )
        val shelf = ContinueWatchingStore.shelf(snapshots, progress)
        assertEquals(listOf("new-half", "old-half"), shelf.map { it.id })
    }

    @Test
    fun `shelf is limited`() {
        val snapshots = (0 until 30).map { video("v$it") }
        val progress = snapshots.associate {
            it.id to WatchProgress(50, 100, lastWatchedAt = 1)
        }
        assertEquals(
            ContinueWatchingStore.SHELF_LIMIT,
            ContinueWatchingStore.shelf(snapshots, progress).size
        )
    }
}
