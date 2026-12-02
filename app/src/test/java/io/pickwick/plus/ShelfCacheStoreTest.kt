package io.pickwick.plus

import io.pickwick.plus.data.ShelfCacheStore
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cache codec is a full [Video] round trip — a field silently dropped here
 * would resurface as "why does a cached shelf lose its badges/ranking", so
 * every field is pinned, defaults included.
 */
class ShelfCacheStoreTest {

    private val video = Video(
        id = "aaaaaaaaaaa",
        url = "https://www.youtube.com/watch?v=aaaaaaaaaaa",
        title = "A title with \"quotes\" & symbols",
        channelName = "Channel",
        channelId = "UCAAAAAAAAAAAAAAAAAAAAAA",
        channelUrl = "https://www.youtube.com/@channel",
        durationSeconds = 754,
        publishedMs = 1_700_000_000_000L,
        thumbnailUrl = "https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg",
        viewCount = 123_456,
        fromNewChannel = true
    )

    @Test
    fun roundTripsEveryVideoField() {
        val sparse = video.copy(
            id = "bbbbbbbbbbb", channelUrl = null, thumbnailUrl = null,
            viewCount = -1, fromNewChannel = false, durationSeconds = 0
        )
        val json = ShelfCacheStore.encode(listOf(video, sparse), savedAtMs = 42L)
        val cached = ShelfCacheStore.decode(json)!!
        assertEquals(42L, cached.savedAtMs)
        assertEquals(listOf(video, sparse), cached.videos)
    }

    @Test
    fun freshnessIsTheTtlBoundary() {
        val cached = ShelfCacheStore.CachedShelf(emptyList(), savedAtMs = 0L)
        assertTrue(cached.isFresh(ShelfCacheStore.TTL_MS - 1))
        assertFalse(cached.isFresh(ShelfCacheStore.TTL_MS))
    }

    @Test
    fun malformedOrEmptyJsonDecodesToNullNotACrash() {
        assertNull(ShelfCacheStore.decode(""))
        assertNull(ShelfCacheStore.decode("not json"))
        assertNull(ShelfCacheStore.decode("{}"))
        // A bad entry is dropped; the rest of the shelf survives.
        val json = ShelfCacheStore.encode(listOf(video), 1L)
            .replace("aaaaaaaaaaa", "")
        assertTrue(ShelfCacheStore.decode(json)!!.videos.isEmpty())
    }
}
