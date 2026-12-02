package io.pickwick.plus

import io.pickwick.plus.data.Card
import io.pickwick.plus.ui.BoardViewModel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The persist-time merge that lets CarService create the "Car" list card
 * while the phone's ViewModel holds an older snapshot — see
 * BoardViewModel.reconciled.
 */
class BoardReconcileTest {

    private fun channel(id: String) = Card(id, Card.TYPE_CHANNEL, "UC$id", id, 0)
    private fun list(id: String, title: String = id) =
        Card(id, Card.TYPE_LIST, "", title, 0)

    @Test
    fun unknownDiskListCardSurvivesASnapshotSave() {
        val snapshot = listOf(channel("a"), channel("b"))
        val disk = listOf(channel("a"), channel("b"), list("car", "Car"))
        val merged = BoardViewModel.reconciled(snapshot, disk, knownIds = setOf("a", "b"))
        assertEquals(listOf("a", "b", "car"), merged.map { it.id })
    }

    @Test
    fun knownButAbsentCardStaysRemoved() {
        // The user removed list "x" on the phone: it's known, not in the
        // snapshot — reconcile must NOT resurrect it from disk.
        val snapshot = listOf(channel("a"))
        val disk = listOf(channel("a"), list("x"))
        val merged = BoardViewModel.reconciled(snapshot, disk, knownIds = setOf("a", "x"))
        assertEquals(listOf("a"), merged.map { it.id })
    }

    @Test
    fun unknownNonListDiskCardsAreNotAdopted() {
        // Only list cards can be externally created (the car's toggle);
        // anything else on disk that the snapshot lacks is stale data.
        val snapshot = listOf(channel("a"))
        val disk = listOf(channel("a"), channel("ghost"))
        val merged = BoardViewModel.reconciled(snapshot, disk, knownIds = setOf("a"))
        assertEquals(listOf("a"), merged.map { it.id })
    }

    @Test
    fun snapshotEditsWinOverDisk() {
        // Rename/reorder in the snapshot survive; the disk copy of the same
        // card never overrides it.
        val snapshot = listOf(channel("b"), channel("a").copy(title = "renamed"))
        val disk = listOf(channel("a"), channel("b"), list("car", "Car"))
        val merged = BoardViewModel.reconciled(snapshot, disk, knownIds = setOf("a", "b"))
        assertEquals(listOf("b", "a", "car"), merged.map { it.id })
        assertEquals("renamed", merged[1].title)
    }
}
