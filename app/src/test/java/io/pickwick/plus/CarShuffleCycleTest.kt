package io.pickwick.plus

import io.pickwick.plus.data.CarShuffleCycle
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class CarShuffleCycleTest {
    private val ids = (1..56).map { "song-$it" }

    @Test fun freshCycleKeepsCurrentAndIncludesEverySongOnce() {
        val cycle = CarShuffleCycle.fresh(ids, "song-12", Random(7))
        assertEquals("song-12", cycle.order.first())
        assertEquals(ids.toSet(), cycle.order.toSet())
        assertEquals(56, cycle.order.size)
        assertNotEquals(ids, cycle.order)
    }

    @Test fun repeatCyclesCoverAllSongsAndNeverRepeatAcrossBoundary() {
        val random = Random(3)
        var cycle = CarShuffleCycle.fresh(ids, ids.first(), random)
        repeat(100) {
            val finishedOrder = cycle.order
            finishedOrder.dropLast(1).forEach { id ->
                cycle = cycle.advance(id, true, random)
                assertEquals(finishedOrder, cycle.order)
                assertTrue(cycle.next.isEmpty())
            }
            val last = finishedOrder.last()
            cycle = cycle.advance(last, true, random)
            assertEquals(ids.toSet(), cycle.next.toSet())
            assertNotEquals(last, cycle.next.first())
            assertEquals(cycle.next.first(), cycle.playbackOrder(last)[1])
            // Serialized/recreated state must preserve the preselected boundary.
            val restored = CarShuffleCycle(cycle.order.toList(), cycle.next.toList())
            assertEquals(cycle, restored.advance(last, true, random))
            val next = cycle.next
            cycle = restored.advance(next.first(), true, random)
            assertEquals(next, cycle.order)
        }
    }

    @Test fun repeatOffDoesNotCreateAnotherCycle() {
        val cycle = CarShuffleCycle(ids).advance(ids.last(), false, Random(1))
        assertTrue(cycle.next.isEmpty())
        assertEquals(ids, cycle.playbackOrder(ids.last()))
    }

    @Test fun editsPreserveRemainingOrderAndInsertNewSongsAfterCurrent() {
        val original = CarShuffleCycle(listOf("a", "b", "c", "d", "e"))
        val updated = original.reconcile(listOf("a", "b", "d", "e", "x", "y"), "b", Random(4))
        assertEquals(listOf("a", "b", "d", "e"), updated.order.filterNot { it in listOf("x", "y") })
        assertTrue(updated.order.indexOf("x") > updated.order.indexOf("b"))
        assertTrue(updated.order.indexOf("y") > updated.order.indexOf("b"))
        assertEquals(6, updated.order.toSet().size)
    }

    @Test fun singleSongAndEmptyListsAreSafe() {
        assertEquals(listOf("a"), CarShuffleCycle(listOf("a")).advance("a", true).next)
        assertTrue(CarShuffleCycle.fresh(emptyList(), null).order.isEmpty())
        assertTrue(CarShuffleCycle(listOf("a")).reconcile(emptyList(), "a").order.isEmpty())
    }
}
