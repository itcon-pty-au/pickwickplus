package io.pickwick.plus.data

import kotlin.random.Random

/** Stable song identities, independent of the player's normal playlist indices. */
data class CarShuffleCycle(
    val order: List<String>,
    val next: List<String> = emptyList()
) {
    fun advance(current: String, repeatAll: Boolean, random: Random = Random.Default): CarShuffleCycle {
        val cycle = if (next.isNotEmpty() && current == next.first())
            CarShuffleCycle(next) else this
        if (!repeatAll) return cycle.copy(next = emptyList())
        if (current != cycle.order.lastOrNull() || cycle.next.isNotEmpty()) return cycle
        val upcoming = cycle.order.shuffled(random).toMutableList()
        if (upcoming.size > 1 && upcoming.first() == current) {
            val other = random.nextInt(1, upcoming.size)
            upcoming[0] = upcoming[other].also { upcoming[other] = current }
        }
        return cycle.copy(next = upcoming)
    }

    // While the final song plays, bridge directly to the next cycle's first.
    // On that transition the complete next cycle becomes the active order.
    fun playbackOrder(current: String?): List<String> =
        if (next.isNotEmpty() && current == order.lastOrNull())
            listOf(current!!) + next.filterNot { it == current }
        else order

    fun reconcile(ids: List<String>, current: String?, random: Random = Random.Default): CarShuffleCycle {
        val kept = order.filter { it in ids }.toMutableList()
        val insertionStart = (kept.indexOf(current) + 1).coerceAtLeast(0)
        ids.filterNot { it in order }.forEach {
            kept.add(random.nextInt(insertionStart, kept.size + 1), it)
        }
        // Membership changes invalidate a precomputed next cycle, not this cycle.
        return if (ids.toSet() == order.toSet()) this else CarShuffleCycle(kept)
    }

    companion object {
        fun fresh(ids: List<String>, current: String?, random: Random = Random.Default) =
            CarShuffleCycle(ids.filter { it == current } + ids.filterNot { it == current }.shuffled(random))
    }
}
