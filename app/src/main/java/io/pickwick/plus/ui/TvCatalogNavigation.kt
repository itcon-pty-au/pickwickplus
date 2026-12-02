package io.pickwick.plus.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin

/** The TV deck owns vertical movement; individual shelves own horizontal scroll. */
@OptIn(ExperimentalFoundationApi::class)
internal object TvManualVerticalScroll : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = 0f
}

internal val LocalTvCatalogNavigation = staticCompositionLocalOf<TvCatalogNavigation?> { null }

/** Pure, bounded input policy: rapid input can schedule one adjacent step, never a backlog. */
internal class TvCatalogStepQueue {
    private var pending = 0
    fun offer(direction: Int) { pending = direction.coerceIn(-1, 1) }
    fun take(): Int = pending.also { pending = 0 }
    fun clear() { pending = 0 }
}

internal class TvCatalogNavigation(private val scope: CoroutineScope) {
    var rows: List<String> = emptyList()
    var openPicker: () -> Unit = {}
    private var selectedKey by mutableStateOf<String?>(null)
    val currentKey: String? get() = selectedKey?.takeIf { it in rows } ?: rows.firstOrNull()
    var moving by mutableStateOf(false)
        private set
    var hasCatalogFocus by mutableStateOf(false)
    val translation = Animatable(0f)
    var pageStridePx = 0f
    private val targets = mutableMapOf<String, LinkedHashMap<String, FocusRequester>>()
    private val rememberedVideos = mutableMapOf<String, String>()
    private val scrollStates = mutableMapOf<String, LazyListState>()
    private val queued = TvCatalogStepQueue()
    private var movement: Job? = null

    fun rowState(row: String): LazyListState = scrollStates.getOrPut(row) { LazyListState() }
    fun register(row: String, video: String, focus: FocusRequester) {
        targets.getOrPut(row) { linkedMapOf() }[video] = focus
    }
    fun unregister(row: String, video: String, focus: FocusRequester) {
        targets[row]?.let { if (it[video] === focus) it.remove(video) }
    }
    fun focused(row: String, video: String) {
        rememberedVideos[row] = video
    }
    fun prune() {
        targets.keys.retainAll(rows.toSet())
        rememberedVideos.keys.retainAll(rows.toSet())
        scrollStates.keys.retainAll(rows.toSet())
    }

    fun move(direction: Int): Boolean {
        if (moving) { queued.offer(direction); return true }
        val current = rows.indexOf(currentKey)
        if (current < 0) return false
        if (rows.getOrNull(current + direction) == null) return direction > 0
        moving = true
        movement = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var step = direction
                while (step != 0) {
                    val from = currentKey
                    val destination = rows.getOrNull(rows.indexOf(from) + step) ?: break
                    // This precomposed page receives focus as motion begins. Its
                    // ring travels with the video and is present at the landing.
                    focusRow(destination)
                    // Adjacent pages are already composed and measured. Only GPU
                    // layer translation changes during motion, never list layout.
                    translation.animateTo(-step * pageStridePx, tween(240, easing = FastOutSlowInEasing))
                    selectedKey = destination.takeIf { it in rows }
                    translation.snapTo(0f)
                    // Transfer while both pages can accept focus, before removing
                    // any outgoing page or disabling its focus target.
                    focusCurrent()
                    withFrameNanos { }
                    step = queued.take()
                }
                focusCurrent()
            } finally {
                queued.clear()
                moving = false
                withContext(NonCancellable) { translation.snapTo(0f) }
            }
        }
        movement?.start()
        return true
    }

    fun cancelMovement() { movement?.cancel(); queued.clear() }

    suspend fun jumpTo(row: String) {
        movement?.cancelAndJoin()
        queued.clear()
        translation.snapTo(0f)
        if (row !in rows) return
        selectedKey = row
        // Unlike toolbar entry, keep this catalog's horizontal position and video.
        withFrameNanos { }
        withFrameNanos { }
        focusCurrent()
    }

    suspend fun restoreFocus() {
        withFrameNanos { }
        withFrameNanos { }
        focusCurrent()
    }

    suspend fun enter(row: String, focus: FocusRequester) {
        movement?.cancel()
        queued.clear()
        translation.snapTo(0f)
        moving = false
        selectedKey = row.takeIf { it in rows }
        rowState(row).scrollToItem(0)
        rememberedVideos.remove(row)
        withFrameNanos { }
        withFrameNanos { }
        // The explicit entry target is the first video, not a spatially chosen neighbor.
        if (targets[row]?.values?.any { it === focus } == true) focus.requestFocus()
        else focusCurrent()
    }

    private fun focusCurrent() = currentKey?.let { focusRow(it) }

    private fun focusRow(row: String) {
        val registered = targets[row] ?: return
        (registered[rememberedVideos[row]] ?: registered.values.firstOrNull())?.requestFocus()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvHorizontalScrolling(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides if (LocalTvCatalogNavigation.current != null)
            TvBoardBringIntoViewSpec else LocalBringIntoViewSpec.current,
        content = content
    )
}
