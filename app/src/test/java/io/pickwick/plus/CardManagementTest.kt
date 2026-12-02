package io.pickwick.plus

import io.pickwick.plus.data.BoardStore
import io.pickwick.plus.data.Card
import io.pickwick.plus.ui.BoardViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Reorder and rename are pure functions on the card list precisely so they can
 * be tested without an Application: the gesture layer (and, later, the TV D-pad
 * slide) only supplies indices.
 */
class CardManagementTest {

    private val board = listOf(
        Card("a", Card.TYPE_CHANNEL, "UCa", "Alpha", 0),
        Card("b", Card.TYPE_CHANNEL, "UCb", "Bravo", 1),
        Card("c", Card.TYPE_CHANNEL, "UCc", "Charlie", 2),
        Card("d", Card.TYPE_CHANNEL, "UCd", "Delta", 3)
    )

    private fun ids(cards: List<Card>) = cards.map { it.id }

    private fun assertReindexed(cards: List<Card>) {
        assertEquals(cards.indices.toList(), cards.map { it.position })
    }

    @Test
    fun movesFirstCardToLastAndReindexes() {
        val moved = BoardViewModel.reorder(board, 0, 3)
        assertEquals(listOf("b", "c", "d", "a"), ids(moved))
        assertReindexed(moved)
    }

    @Test
    fun movesLastCardToFirstAndReindexes() {
        val moved = BoardViewModel.reorder(board, 3, 0)
        assertEquals(listOf("d", "a", "b", "c"), ids(moved))
        assertReindexed(moved)
    }

    @Test
    fun movesOneStepInEitherDirection() {
        assertEquals(listOf("a", "c", "b", "d"), ids(BoardViewModel.reorder(board, 1, 2)))
        assertEquals(listOf("a", "c", "b", "d"), ids(BoardViewModel.reorder(board, 2, 1)))
    }

    @Test
    fun sameIndexIsANoOp() {
        val moved = BoardViewModel.reorder(board, 2, 2)
        assertEquals(ids(board), ids(moved))
        assertEquals(board, moved)
    }

    @Test
    fun outOfBoundsIndicesAreClamped() {
        // A fling past the end of the board means "last", not an exception.
        val movedToEnd = BoardViewModel.reorder(board, 0, 99)
        assertEquals(listOf("b", "c", "d", "a"), ids(movedToEnd))
        assertReindexed(movedToEnd)
        val movedFromEnd = BoardViewModel.reorder(board, 99, -5)
        assertEquals(listOf("d", "a", "b", "c"), ids(movedFromEnd))
        assertReindexed(movedFromEnd)
        val movedFromNegative = BoardViewModel.reorder(board, -3, 0)
        assertEquals(ids(board), ids(movedFromNegative))
        assertReindexed(movedFromNegative)
    }

    /**
     * The drag gesture (see ui/Reorder.kt's reorderIfNeeded) never jumps a card
     * straight from its pick-up index to its drop index — it walks it one
     * neighbour-slot at a time as the finger crosses each midpoint, firing
     * `onMove(from, to)` at every step. That chain has to land in the same
     * place as a single `reorder(cards, origin, finalIndex)` call, or the
     * live in-memory drag preview and the final committed drop disagree.
     */
    @Test
    fun chainedSingleSlotMovesEqualOneDirectReorder() {
        // "a" walked forward one slot at a time from 0 to 3.
        var chained = board
        var cur = 0
        for (next in intArrayOf(1, 2, 3)) {
            chained = BoardViewModel.reorder(chained, cur, next)
            cur = next
        }
        assertEquals(BoardViewModel.reorder(board, 0, 3), chained)
        assertReindexed(chained)

        // "d" walked backward one slot at a time from 3 to 0.
        chained = board
        cur = 3
        for (next in intArrayOf(2, 1, 0)) {
            chained = BoardViewModel.reorder(chained, cur, next)
            cur = next
        }
        assertEquals(BoardViewModel.reorder(board, 3, 0), chained)
        assertReindexed(chained)

        // "b" walked forward two slots (1 -> 2 -> 3), the reorder equivalent
        // of a shorter drag that doesn't cross the whole board.
        chained = board
        cur = 1
        for (next in intArrayOf(2, 3)) {
            chained = BoardViewModel.reorder(chained, cur, next)
            cur = next
        }
        assertEquals(BoardViewModel.reorder(board, 1, 3), chained)
        assertReindexed(chained)
    }

    @Test
    fun boardsTooShortToReorderAreReturnedUntouched() {
        assertSame(emptyList<Card>(), BoardViewModel.reorder(emptyList(), 0, 0))
        val one = listOf(board[0])
        assertSame(one, BoardViewModel.reorder(one, 0, 5))
    }

    @Test
    fun renameSetsTheTitleAndTrimsIt() {
        val renamed = BoardViewModel.renamed(board, "b", "  Bravo Six  ")
        assertEquals("Bravo Six", renamed.first { it.id == "b" }.title)
        // Only the named card changes.
        assertEquals("Alpha", renamed.first { it.id == "a" }.title)
    }

    @Test
    fun blankRenameKeepsTheOldTitle() {
        assertSame(board, BoardViewModel.renamed(board, "b", ""))
        assertSame(board, BoardViewModel.renamed(board, "b", "   \n "))
    }

    @Test
    fun renamingAnUnknownCardChangesNothing() {
        assertEquals(board, BoardViewModel.renamed(board, "nope", "Whatever"))
    }

    @Test
    fun renamingATopicCardLeavesItsQueryAndChannelsAlone() {
        val topic = Card.topic("woodworking", position = 0)
            .copy(channelIds = listOf("UCaaa", "UCbbb"))
        val renamed = BoardViewModel.renamed(listOf(topic), topic.id, "Shop stuff").single()
        assertEquals("Shop stuff", renamed.title)
        assertEquals("woodworking", renamed.query)
        assertEquals(listOf("UCaaa", "UCbbb"), renamed.channelIds)
    }

    @Test
    fun reorderedBoardRoundTripsThroughTheStoreInItsNewOrder() {
        val moved = BoardViewModel.reorder(BoardViewModel.reorder(board, 0, 3), 0, 1)
        assertEquals(listOf("c", "b", "d", "a"), ids(moved))
        val decoded = BoardStore.decode(BoardStore.encode(moved))
        assertEquals(moved, decoded)
        // Decode sorts by position, so the persisted order is the drop order.
        assertEquals(listOf("c", "b", "d", "a"), ids(decoded))
    }

    @Test
    fun renamedBoardRoundTripsThroughTheStore() {
        val renamed = BoardViewModel.renamed(board, "d", "Delta Force")
        assertEquals(renamed, BoardStore.decode(BoardStore.encode(renamed)))
    }
}
