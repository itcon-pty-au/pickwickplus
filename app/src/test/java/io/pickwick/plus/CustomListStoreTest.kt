package io.pickwick.plus

import io.pickwick.plus.data.CustomListStore
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomListStoreTest {

    private fun video(id: String) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = "t-$id",
        channelName = "c",
        channelId = "UCx",
        durationSeconds = 100,
        publishedMs = 0,
        thumbnailUrl = null
    )

    @Test
    fun appendsAtTheEnd() {
        val one = CustomListStore.added(emptyList(), video("a"))
        val two = CustomListStore.added(one, video("b"))
        assertEquals(listOf("a", "b"), two.map { it.id })
    }

    @Test
    fun reAddingIsANoOpThatKeepsOrder() {
        val list = listOf(video("a"), video("b"), video("c"))
        // The curated order must not change — no bump-to-front, no duplicate.
        assertEquals(list, CustomListStore.added(list, video("b")))
    }

    @Test
    fun corruptJsonReadsAsEmptyList() {
        assertTrue(CustomListStore.decode("").isEmpty())
        assertTrue(CustomListStore.decode("not json").isEmpty())
    }
}
