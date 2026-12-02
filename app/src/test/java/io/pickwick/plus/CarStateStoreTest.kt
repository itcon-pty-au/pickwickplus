package io.pickwick.plus

import io.pickwick.plus.data.CarStateStore
import io.pickwick.plus.data.CarShuffleCycle
import io.pickwick.plus.data.Video
import io.pickwick.plus.ui.CarService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarStateStoreTest {

    @Test
    fun sessionRoundTripsExactCycleCursorAndPendingBoundary() {
        val saved = CarStateStore.SavedQueue("card:car-list",
            listOf(video("a"), video("b"), video("c")), "b", 12345L,
            CarShuffleCycle(listOf("c", "a", "b"), listOf("a", "b", "c")))
        val restored = CarStateStore.decodeQueue(CarStateStore.encodeSession(saved).toString())!!
        assertEquals(saved, restored)
        assertEquals(listOf("b", "a", "c"), restored.cycle.playbackOrder(restored.currentVideoId))
    }

    @Test
    fun legacyQueueHasNoFabricatedPositionOrShuffleOrder() {
        val restored = CarStateStore.decodeQueue(
            CarStateStore.encodeQueue("card:car-list", listOf(video("a"))).toString())!!
        assertNull(restored.positionMs)
        assertEquals(emptyList<String>(), restored.cycle.order)
    }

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
    fun queueRoundTripsWithParent() {
        val videos = listOf(video("a"), video("b"), video("c"))
        val json = CarStateStore.encodeQueue("card:car-list", videos).toString()
        val decoded = CarStateStore.decodeQueue(json)!!
        assertEquals("card:car-list", decoded.parentId)
        assertEquals(listOf("a", "b", "c"), decoded.videos.map { it.id })
    }

    @Test
    fun queueRoundTripsWithoutParent() {
        val json = CarStateStore.encodeQueue(null, listOf(video("a"))).toString()
        val decoded = CarStateStore.decodeQueue(json)!!
        assertNull(decoded.parentId)
        assertEquals(listOf("a"), decoded.videos.map { it.id })
    }

    @Test
    fun corruptOrEmptyQueueDecodesToNull() {
        assertNull(CarStateStore.decodeQueue(""))
        assertNull(CarStateStore.decodeQueue("not json"))
        // A queue with no videos is nothing to restore.
        assertNull(
            CarStateStore.decodeQueue(
                CarStateStore.encodeQueue("card:x", emptyList()).toString()
            )
        )
    }

    @Test
    fun restoredSpeedSnapsToTheCycleValues() {
        assertEquals(1.25f, CarService.sanitizedSpeed(1.25f), 0f)
        // Float drift within tolerance still matches its step.
        assertEquals(1.5f, CarService.sanitizedSpeed(1.501f), 0f)
        // Anything the button can't reach falls back to 1×.
        assertEquals(1f, CarService.sanitizedSpeed(0.75f), 0f)
        assertEquals(1f, CarService.sanitizedSpeed(Float.NaN), 0f)
    }
}
