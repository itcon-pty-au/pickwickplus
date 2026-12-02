package io.pickwick.plus.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Drag-to-reorder for a [LazyListState], built out of Compose primitives only —
 * no Accompanist, no third-party reorder library (this project ships no
 * dependency it can't rebuild against a broken extractor at short notice).
 *
 * The gesture layer is deliberately thin: it converts a vertical drag into
 * `onMove(from, to)` calls and one `onDrop(origin, final)`. Everything about
 * *what a move means* lives in the ViewModel, so the same reorder can later be
 * driven by a D-pad long-press + slide on TV without touching this file.
 *
 * Visual bookkeeping follows the standard trick: the picked-up item's *layout*
 * position keeps changing as the list reorders underneath it, so the item is
 * translated by `(offset it had at pick-up + finger travel) - (offset it has
 * now)`. That keeps the floating card glued to the finger across any number of
 * intermediate reorders.
 */
@Stable
class ReorderState internal constructor(
    val listState: LazyListState,
    private val scope: CoroutineScope,
    /** Number of reorderable items — trailing items (the "+ Add card" tile) are
     *  laid out in the same list and must never be a drop target. */
    private val itemCount: () -> Int,
    /**
     * Non-reorderable items laid out *before* the reorderable ones (the
     * Continue Watching / Watch Later shelves). They shift every LazyList
     * index, so callbacks subtract this to speak in card indices — and they
     * are never a drop target either.
     */
    private val leadingItems: () -> Int,
    private val onMove: (from: Int, to: Int) -> Unit,
    private val onDrop: (from: Int, to: Int) -> Unit,
    private val enabled: () -> Boolean = { true }
) {
    /** Key of the picked-up item, or null when no drag is in flight. */
    var draggingKey: Any? by mutableStateOf(null)
        private set

    /** Live index of the dragged item; moves as the list reorders under it. */
    private var index = -1

    /** Where the drag started, so a drop is one move, not a chain of swaps. */
    private var origin = -1
    private var initialOffset = 0
    private var itemSize = 0

    /** Signed finger travel since pick-up, adjusted for any auto-scroll. */
    private var distance by mutableFloatStateOf(0f)

    /** Auto-scroll rate in px/frame; recomputed on every drag event. */
    private var scrollSpeed by mutableFloatStateOf(0f)
    private var autoScrollJob: Job? = null

    private val draggingInfo: LazyListItemInfo?
        get() = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == draggingKey }

    /** Vertical translation, in px, to apply to the item with [key]. */
    fun offsetFor(key: Any): Float {
        if (key != draggingKey) return 0f
        return initialOffset + distance - (draggingInfo?.offset ?: initialOffset)
    }

    fun onDragStart(key: Any) {
        if (!enabled()) return
        // Defensive: a prior drag that ended without a clean onDragEnd/cancelDrag
        // (e.g. the composable holding it left composition) must not leave its
        // pump running underneath this new drag.
        autoScrollJob?.cancel()
        val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        draggingKey = key
        index = info.index
        origin = info.index
        initialOffset = info.offset
        itemSize = info.size
        distance = 0f
        scrollSpeed = 0f
        // One frame-paced pump for the whole drag rather than a job per edge
        // entry: the finger can sit still at the edge and must keep scrolling.
        autoScrollJob = scope.launch {
            while (isActive) {
                withFrameNanos { }
                // Refreshed every frame, not just on finger movement: a
                // stationary finger sitting in the edge zone must keep scrolling.
                updateAutoScroll()
                val speed = scrollSpeed
                if (speed != 0f) {
                    // layoutInfo is only current up to this point — reorder
                    // first, then scroll, so the next frame's offsets already
                    // reflect this scroll rather than lagging a frame behind.
                    reorderIfNeeded()
                    listState.scrollBy(speed)
                }
            }
        }
    }

    fun onDrag(delta: Float) {
        if (draggingKey == null) return
        distance += delta
        reorderIfNeeded()
        updateAutoScroll()
    }

    fun onDragEnd() {
        val from = origin
        val to = index
        autoScrollJob?.cancel()
        autoScrollJob = null
        scrollSpeed = 0f
        draggingKey = null
        index = -1
        origin = -1
        distance = 0f
        // Always fire, even when from == to (moveCard no-ops on that): the
        // caller uses this as the one "drag is over" signal to clear its own
        // in-memory reorder state, not just as a "something moved" signal.
        val lead = leadingItems()
        if (from >= lead && to >= lead) onDrop(from - lead, to - lead)
    }

    /**
     * Abandons the in-flight drag without committing a move — used when the
     * dragged composable leaves composition (e.g. the board changed size
     * mid-drag) rather than receiving a normal onDragEnd/onDragCancel.
     */
    fun cancelDrag() {
        autoScrollJob?.cancel()
        autoScrollJob = null
        scrollSpeed = 0f
        draggingKey = null
        index = -1
        origin = -1
        distance = 0f
    }

    /**
     * The dragged card takes a neighbour's slot once it covers that
     * neighbour's midpoint — hysteresis for free, so a card hovering on a
     * boundary doesn't flap between two positions.
     */
    private fun reorderIfNeeded() {
        val start = initialOffset + distance
        val end = start + itemSize
        val count = itemCount()
        val lead = leadingItems()
        val target = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            item.index != index && (item.index - lead) in 0 until count &&
                (item.offset + item.size / 2f) in start..end
        } ?: return
        onMove(index - lead, target.index - lead)
        index = target.index
    }

    private fun updateAutoScroll() {
        val info = listState.layoutInfo
        val start = initialOffset + distance
        val end = start + itemSize
        val edge = EDGE_PX
        scrollSpeed = when {
            end > info.viewportEndOffset - edge ->
                ((end - (info.viewportEndOffset - edge)) / edge).coerceAtMost(1f) * MAX_SPEED
            start < info.viewportStartOffset + edge ->
                -((info.viewportStartOffset + edge - start) / edge).coerceAtMost(1f) * MAX_SPEED
            else -> 0f
        }
    }

    private companion object {
        /** Distance from a viewport edge at which auto-scroll kicks in. */
        const val EDGE_PX = 140f
        const val MAX_SPEED = 22f
    }
}

@Composable
fun rememberReorderState(
    itemCount: () -> Int,
    onMove: (from: Int, to: Int) -> Unit,
    onDrop: (from: Int, to: Int) -> Unit,
    leadingItems: () -> Int = { 0 },
    /**
     * Checked at pick-up: when false the drag never starts — no lift, no
     * haptic, no float-then-silently-discard. The board uses this while its
     * favorites filter is on, where visible indices aren't board indices.
     */
    enabled: () -> Boolean = { true }
): ReorderState {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // The lambdas are read through the latest recomposition's values via the
    // remembered wrappers below, so the state object itself never needs to be
    // recreated (recreating it mid-drag would drop the drag).
    val moveRef = remember { mutableStateOf(onMove) }
    val dropRef = remember { mutableStateOf(onDrop) }
    val countRef = remember { mutableStateOf(itemCount) }
    val leadRef = remember { mutableStateOf(leadingItems) }
    val enabledRef = remember { mutableStateOf(enabled) }
    moveRef.value = onMove
    dropRef.value = onDrop
    countRef.value = itemCount
    leadRef.value = leadingItems
    enabledRef.value = enabled
    return remember(listState, scope) {
        ReorderState(
            listState = listState,
            scope = scope,
            itemCount = { countRef.value() },
            leadingItems = { leadRef.value() },
            onMove = { from, to -> moveRef.value(from, to) },
            onDrop = { from, to -> dropRef.value(from, to) },
            enabled = { enabledRef.value() }
        )
    }
}
